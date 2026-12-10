/*
 * Copyright 2024 The gRPC Authors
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

import com.google.common.io.BaseEncoding;
import com.google.common.util.concurrent.MoreExecutors;
import com.google.protobuf.Any;
import com.google.protobuf.ByteString;
import io.envoyproxy.envoy.config.core.v3.GrpcService;
import io.envoyproxy.envoy.config.core.v3.HeaderValue;
import io.envoyproxy.envoy.config.core.v3.HeaderValueOption;
import io.envoyproxy.envoy.extensions.filters.http.ext_proc.v3.ExtProcOverrides;
import io.envoyproxy.envoy.extensions.filters.http.ext_proc.v3.ExtProcPerRoute;
import io.envoyproxy.envoy.extensions.filters.http.ext_proc.v3.ExternalProcessor;
import io.envoyproxy.envoy.extensions.filters.http.ext_proc.v3.HeaderForwardingRules;
import io.envoyproxy.envoy.extensions.filters.http.ext_proc.v3.ProcessingMode;
import io.envoyproxy.envoy.service.ext_proc.v3.BodyMutation;
import io.envoyproxy.envoy.service.ext_proc.v3.BodyResponse;
import io.envoyproxy.envoy.service.ext_proc.v3.CommonResponse;
import io.envoyproxy.envoy.service.ext_proc.v3.ExternalProcessorGrpc;
import io.envoyproxy.envoy.service.ext_proc.v3.HeaderMutation;
import io.envoyproxy.envoy.service.ext_proc.v3.HeadersResponse;
import io.envoyproxy.envoy.service.ext_proc.v3.HttpBody;
import io.envoyproxy.envoy.service.ext_proc.v3.ImmediateResponse;
import io.envoyproxy.envoy.service.ext_proc.v3.ProcessingRequest;
import io.envoyproxy.envoy.service.ext_proc.v3.ProcessingResponse;
import io.envoyproxy.envoy.service.ext_proc.v3.StreamedBodyResponse;
import io.envoyproxy.envoy.service.ext_proc.v3.TrailersResponse;
import io.grpc.CallOptions;
import io.grpc.Channel;
import io.grpc.ClientCall;
import io.grpc.ClientInterceptor;
import io.grpc.ClientInterceptors;
import io.grpc.Context;
import io.grpc.Deadline;
import io.grpc.ForwardingClientCall.SimpleForwardingClientCall;
import io.grpc.ManagedChannel;
import io.grpc.Metadata;
import io.grpc.MethodDescriptor;
import io.grpc.NameResolver;
import io.grpc.NameResolverProvider;
import io.grpc.NameResolverRegistry;
import io.grpc.ServerCall;
import io.grpc.ServerCallHandler;
import io.grpc.ServerInterceptor;
import io.grpc.ServerInterceptors;
import io.grpc.ServerServiceDefinition;
import io.grpc.Status;
import io.grpc.inprocess.InProcessChannelBuilder;
import io.grpc.inprocess.InProcessServerBuilder;
import io.grpc.internal.FakeClock;
import io.grpc.stub.ClientCalls;
import io.grpc.stub.ServerCallStreamObserver;
import io.grpc.stub.ServerCalls;
import io.grpc.stub.StreamObserver;
import io.grpc.testing.GrpcCleanupRule;
import io.grpc.util.MutableHandlerRegistry;
import io.grpc.xds.ConfigOrError;
import io.grpc.xds.ExternalProcessorFilter.ExternalProcessorFilterConfig;
import io.grpc.xds.ExternalProcessorFilter.ExternalProcessorFilterOverrideConfig;
import io.grpc.xds.Filter;
import io.grpc.xds.XdsNameResolver;
import io.grpc.xds.client.Bootstrapper;
import io.grpc.xds.client.EnvoyProtoData.Node;
import io.grpc.xds.internal.grpcservice.CachedChannelManager;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.SocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;
import org.mockito.Mockito;

/**
 * Unit tests for {@link ExternalProcessorFilter}.
 */
@RunWith(JUnit4.class)
public class ExternalProcessorClientInterceptorTest {
  static {
    System.setProperty("GRPC_EXPERIMENTAL_XDS_EXT_PROC_ON_CLIENT", "true");
  }

  @Rule
  public final GrpcCleanupRule grpcCleanup = new GrpcCleanupRule();

  private MutableHandlerRegistry dataPlaneServiceRegistry;

  private String dataPlaneServerName;
  private String extProcServerName;
  private final FakeClock fakeClock = new FakeClock();
  private ScheduledExecutorService scheduler;
  private ExternalProcessorFilter.Provider provider;
  private static final Filter.FilterContext FAKE_CONTEXT = Filter.FilterContext.create(
      "test-filter", new io.grpc.MetricRecorder() {});
  private static final CallOptions DEFAULT_CALL_OPTIONS = CallOptions.DEFAULT
      .withOption(XdsNameResolver.CLUSTER_SELECTION_KEY, "backend-service-metric");
  private Filter.FilterConfigParseContext filterContext;
  private Bootstrapper.BootstrapInfo bootstrapInfo;
  private Bootstrapper.ServerInfo serverInfo;

  // Define a simple test service
  private static final MethodDescriptor<String, String> METHOD_SAY_HELLO =
      MethodDescriptor.<String, String>newBuilder()
          .setType(MethodDescriptor.MethodType.UNARY)
          .setFullMethodName("test.TestService/SayHello")
          .setRequestMarshaller(new StringMarshaller())
          .setResponseMarshaller(new StringMarshaller())
          .build();

  private static final MethodDescriptor<String, String> METHOD_CLIENT_STREAMING =
      MethodDescriptor.<String, String>newBuilder()
          .setType(MethodDescriptor.MethodType.CLIENT_STREAMING)
          .setFullMethodName("test.TestService/ClientStreaming")
          .setRequestMarshaller(new StringMarshaller())
          .setResponseMarshaller(new StringMarshaller())
          .build();

  private static final MethodDescriptor<String, String> METHOD_BIDI_STREAMING =
      MethodDescriptor.<String, String>newBuilder()
          .setType(MethodDescriptor.MethodType.BIDI_STREAMING)
          .setFullMethodName("test.TestService/BidiStreaming")
          .setRequestMarshaller(new StringMarshaller())
          .setResponseMarshaller(new StringMarshaller())
          .build();

  private static class StringMarshaller implements MethodDescriptor.Marshaller<String> {
    @Override
    public InputStream stream(String value) {
      return new ByteArrayInputStream(value.getBytes(StandardCharsets.UTF_8));
    }

    @Override
    public String parse(InputStream stream) {
      try {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        int nRead;
        byte[] data = new byte[1024];
        while ((nRead = stream.read(data, 0, data.length)) != -1) {
          buffer.write(data, 0, nRead);
        }
        buffer.flush();
        return new String(buffer.toByteArray(), StandardCharsets.UTF_8);
      } catch (IOException e) {
        throw new RuntimeException(e);
      }
    }
  }

  private static class InProcessNameResolverProvider extends NameResolverProvider {
    @Override
    public NameResolver newNameResolver(URI targetUri, NameResolver.Args args) {
      if ("in-process".equals(targetUri.getScheme())) {
        return new NameResolver() {
          @Override
          public String getServiceAuthority() {
            return "localhost";
          }

          @Override
          public void start(Listener2 listener) {
          }

          @Override
          public void shutdown() {
          }
        };
      }
      return null;
    }

    @Override
    protected boolean isAvailable() {
      return true;
    }

    @Override
    protected int priority() {
      return 5;
    }

    @Override
    public String getDefaultScheme() {
      return "in-process";
    }

    @Override
    public Collection<Class<? extends SocketAddress>> getProducedSocketAddressTypes() {
      return Collections.emptyList();
    }
  }

  @Before
  public void setUp() throws Exception {
    NameResolverRegistry.getDefaultRegistry().register(new InProcessNameResolverProvider());

    dataPlaneServiceRegistry = new MutableHandlerRegistry();
    dataPlaneServerName = InProcessServerBuilder.generateName();
    extProcServerName = InProcessServerBuilder.generateName();
    scheduler = fakeClock.getScheduledExecutorService();
    provider = new ExternalProcessorFilter.Provider();

    bootstrapInfo =
        Bootstrapper.BootstrapInfo.builder()
            .node(Node.newBuilder().build())
            .servers(
                Collections.singletonList(
                    Bootstrapper.ServerInfo.create(
                        "test_target", Collections.emptyMap())))
            .build();

    serverInfo =
        Bootstrapper.ServerInfo.create(
            "test_target", Collections.emptyMap(), false, true, false, false, null);
    
    filterContext = Filter.FilterConfigParseContext.builder()
        .bootstrapInfo(bootstrapInfo)
        .serverInfo(serverInfo)
        .build();

    grpcCleanup.register(InProcessServerBuilder.forName(dataPlaneServerName)
        .fallbackHandlerRegistry(dataPlaneServiceRegistry)
        .directExecutor()
        .build().start());
  }



  private ExternalProcessor.Builder createBaseProto(String targetName) {
    return ExternalProcessor.newBuilder()
        .setGrpcService(GrpcService.newBuilder()
            .setGoogleGrpc(GrpcService.GoogleGrpc.newBuilder()
                .setTargetUri("in-process:///" + targetName)
                .addChannelCredentialsPlugin(Any.newBuilder()
                    .setTypeUrl("type.googleapis.com/envoy.extensions.grpc_service." 
                + "channel_credentials.insecure.v3.InsecureCredentials")
                    .build())
                .build())
            .build());
  }


  // --- Category 1: Configuration Override ---

  @Test
  public void givenOverrideConfig_whenGrpcServiceOverridden_thenUsesNewService() throws Exception {
    ExternalProcessor parentProto = createBaseProto(extProcServerName)
        .setGrpcService(GrpcService.newBuilder()
            .setGoogleGrpc(GrpcService.GoogleGrpc.newBuilder()
                .setTargetUri("in-process:///parent")
                .addChannelCredentialsPlugin(Any.newBuilder()
                    .setTypeUrl("type.googleapis.com/envoy.extensions.grpc_service." 
                + "channel_credentials.insecure.v3.InsecureCredentials")
                    .build())
                .build())
            .build())
        .build();
    
    GrpcService overrideService = GrpcService.newBuilder()
        .setGoogleGrpc(GrpcService.GoogleGrpc.newBuilder()
            .setTargetUri("in-process:///override")
            .addChannelCredentialsPlugin(Any.newBuilder()
                .setTypeUrl("type.googleapis.com/envoy.extensions.grpc_service." 
                + "channel_credentials.insecure.v3.InsecureCredentials")
                .build())
            .build())
        .build();
    ExtProcPerRoute perRoute = ExtProcPerRoute.newBuilder()
        .setOverrides(ExtProcOverrides.newBuilder()
            .setGrpcService(overrideService)
            .build())
        .build();

    ConfigOrError<ExternalProcessorFilterConfig> parentResult = 
        provider.parseFilterConfig(Any.pack(parentProto), filterContext);
    assertThat(parentResult.errorDetail).isNull();
    ExternalProcessorFilterConfig parentConfig = parentResult.config;
    ConfigOrError<ExternalProcessorFilterOverrideConfig> overrideResult = 
        provider.parseFilterConfigOverride(Any.pack(perRoute), filterContext);
    assertThat(overrideResult.errorDetail).isNull();
    ExternalProcessorFilterOverrideConfig overrideConfig = overrideResult.config;

    ExternalProcessorFilter filter = new ExternalProcessorFilter(FAKE_CONTEXT);
    ExternalProcessorClientInterceptor interceptor = (ExternalProcessorClientInterceptor)
        filter.buildClientInterceptor(parentConfig, overrideConfig, scheduler);

    assertThat(interceptor.getFilterConfig().getExternalProcessor().getGrpcService()
        .getGoogleGrpc().getTargetUri()).isEqualTo("in-process:///override");
  }

  @Test
  public void givenOverrideConfig_whenOverridesMissing_thenFallsBackToDefaultInstance()
      throws Exception {
    ExtProcPerRoute perRoute = ExtProcPerRoute.newBuilder().build();

    ConfigOrError<ExternalProcessorFilterOverrideConfig> overrideResult = 
        provider.parseFilterConfigOverride(Any.pack(perRoute), filterContext);
    assertThat(overrideResult.errorDetail).isNull();
    ExternalProcessorFilterOverrideConfig overrideConfig = overrideResult.config;

    assertThat(overrideConfig.hasProcessingMode()).isFalse();
    assertThat(overrideConfig.hasRequestAttributes()).isFalse();
    assertThat(overrideConfig.hasResponseAttributes()).isFalse();
    assertThat(overrideConfig.hasGrpcService()).isFalse();
    assertThat(overrideConfig.hasFailureModeAllow()).isFalse();
    assertThat(overrideConfig.getGrpcServiceConfig()).isNull();
  }

  @Test
  public void givenOverrideConfig_whenFailureModeAllowOverridden_thenTakesEffect()
      throws Exception {
    ExternalProcessor parentProto = createBaseProto(extProcServerName)
        .setFailureModeAllow(false)
        .build();
    ExtProcPerRoute perRoute = ExtProcPerRoute.newBuilder()
        .setOverrides(ExtProcOverrides.newBuilder()
            .setFailureModeAllow(com.google.protobuf.BoolValue.of(true))
            .build())
        .build();

    ConfigOrError<ExternalProcessorFilterConfig> parentResult = 
        provider.parseFilterConfig(Any.pack(parentProto), filterContext);
    assertThat(parentResult.errorDetail).isNull();
    ExternalProcessorFilterConfig parentConfig = parentResult.config;
    ConfigOrError<ExternalProcessorFilterOverrideConfig> overrideResult = 
        provider.parseFilterConfigOverride(Any.pack(perRoute), filterContext);
    assertThat(overrideResult.errorDetail).isNull();
    ExternalProcessorFilterOverrideConfig overrideConfig = overrideResult.config;

    ExternalProcessorFilter filter = new ExternalProcessorFilter(FAKE_CONTEXT);
    ExternalProcessorClientInterceptor interceptor = (ExternalProcessorClientInterceptor)
        filter.buildClientInterceptor(parentConfig, overrideConfig, scheduler);

    assertThat(interceptor.getFilterConfig().getFailureModeAllow()).isTrue();
  }



  @Test
  public void givenOverrideConfig_whenOtherFieldsOverridden_thenReplaced() throws Exception {
    ExternalProcessor parentProto = createBaseProto(extProcServerName)
        .addRequestAttributes("attr1")
        .addResponseAttributes("attr2")
        .setFailureModeAllow(false)
        .build();
    
    GrpcService overrideService = GrpcService.newBuilder()
        .setGoogleGrpc(GrpcService.GoogleGrpc.newBuilder()
            .setTargetUri("in-process:///overridden")
            .addChannelCredentialsPlugin(Any.newBuilder()
                .setTypeUrl("type.googleapis.com/envoy.extensions.grpc_service." 
                + "channel_credentials.insecure.v3.InsecureCredentials")
                .build())
            .build())
        .build();
    ExtProcPerRoute perRoute = ExtProcPerRoute.newBuilder()
        .setOverrides(ExtProcOverrides.newBuilder()
            .addRequestAttributes("attr3")
            .addResponseAttributes("attr4")
            .setGrpcService(overrideService)
            .setFailureModeAllow(com.google.protobuf.BoolValue.of(true))
            .build())
        .build();

    ConfigOrError<ExternalProcessorFilterConfig> parentResult = 
        provider.parseFilterConfig(Any.pack(parentProto), filterContext);
    ExternalProcessorFilterConfig parentConfig = parentResult.config;
    ConfigOrError<ExternalProcessorFilterOverrideConfig> overrideResult = 
        provider.parseFilterConfigOverride(Any.pack(perRoute), filterContext);
    ExternalProcessorFilterOverrideConfig overrideConfig = overrideResult.config;

    ExternalProcessorFilter filter = new ExternalProcessorFilter(FAKE_CONTEXT);
    ExternalProcessorClientInterceptor interceptor = (ExternalProcessorClientInterceptor)
        filter.buildClientInterceptor(parentConfig, overrideConfig, scheduler);
    ExternalProcessor mergedProto = interceptor.getFilterConfig().getExternalProcessor();

    assertThat(mergedProto.getRequestAttributesList()).containsExactly("attr3");
    assertThat(mergedProto.getResponseAttributesList()).containsExactly("attr4");
    assertThat(mergedProto.getGrpcService()).isEqualTo(overrideService);
    assertThat(interceptor.getFilterConfig().getFailureModeAllow()).isTrue();
  }

  @Test
  public void givenOverrideConfig_whenProcessingModeOverridden_thenReplacesWholeMode()
      throws Exception {
    ExternalProcessor parentProto = createBaseProto(extProcServerName)
        .setProcessingMode(ProcessingMode.newBuilder()
            .setRequestHeaderMode(ProcessingMode.HeaderSendMode.SKIP)
            .setRequestBodyMode(ProcessingMode.BodySendMode.NONE)
            .setResponseHeaderMode(ProcessingMode.HeaderSendMode.SEND)
            .setResponseBodyMode(ProcessingMode.BodySendMode.GRPC)
            .setResponseTrailerMode(ProcessingMode.HeaderSendMode.SEND)
            .build())
        .build();
    ExtProcPerRoute perRoute = ExtProcPerRoute.newBuilder()
        .setOverrides(ExtProcOverrides.newBuilder()
            .setProcessingMode(ProcessingMode.newBuilder()
                .setRequestBodyMode(ProcessingMode.BodySendMode.GRPC).build())
            .build())
        .build();

    ConfigOrError<ExternalProcessorFilterConfig> parentResult = 
        provider.parseFilterConfig(Any.pack(parentProto), filterContext);
    assertThat(parentResult.errorDetail).isNull();
    ExternalProcessorFilterConfig parentConfig = parentResult.config;
    ConfigOrError<ExternalProcessorFilterOverrideConfig> overrideResult = 
        provider.parseFilterConfigOverride(Any.pack(perRoute), filterContext);
    assertThat(overrideResult.errorDetail).isNull();
    ExternalProcessorFilterOverrideConfig overrideConfig = overrideResult.config;

    ExternalProcessorFilter filter = new ExternalProcessorFilter(FAKE_CONTEXT);
    ExternalProcessorClientInterceptor interceptor = (ExternalProcessorClientInterceptor)
        filter.buildClientInterceptor(parentConfig, overrideConfig, scheduler);

    ProcessingMode mergedMode = 
        interceptor.getFilterConfig().getExternalProcessor().getProcessingMode();
    // Full replacement: requestBodyMode becomes GRPC, others become defaults (0/DEFAULT/NONE)
    assertThat(mergedMode.getRequestBodyMode()).isEqualTo(ProcessingMode.BodySendMode.GRPC);
    assertThat(mergedMode.getRequestHeaderMode()).isEqualTo(ProcessingMode.HeaderSendMode.DEFAULT);
    assertThat(mergedMode.getResponseHeaderMode()).isEqualTo(ProcessingMode.HeaderSendMode.DEFAULT);
    assertThat(mergedMode.getResponseBodyMode()).isEqualTo(ProcessingMode.BodySendMode.NONE);
  }

  @Test
  public void givenOverrideConfig_whenAllFieldsOverridden_thenAllTakeEffect() throws Exception {
    ExternalProcessor parentProto = createBaseProto(extProcServerName)
        .setFailureModeAllow(false)
        .build();
    
    GrpcService overrideService = GrpcService.newBuilder()
        .setGoogleGrpc(GrpcService.GoogleGrpc.newBuilder()
            .setTargetUri("in-process:///override")
            .addChannelCredentialsPlugin(Any.newBuilder()
                .setTypeUrl("type.googleapis.com/envoy.extensions.grpc_service." 
                + "channel_credentials.insecure.v3.InsecureCredentials")
                .build())
            .build())
        .build();
    ExtProcPerRoute perRoute = ExtProcPerRoute.newBuilder()
        .setOverrides(ExtProcOverrides.newBuilder()
            .setFailureModeAllow(com.google.protobuf.BoolValue.of(true))
            .setGrpcService(overrideService)
            .setProcessingMode(ProcessingMode.newBuilder()
                .setRequestBodyMode(ProcessingMode.BodySendMode.GRPC).build())
            .addRequestAttributes("attr-over")
            .build())
        .build();

    ConfigOrError<ExternalProcessorFilterConfig> parentResult = 
        provider.parseFilterConfig(Any.pack(parentProto), filterContext);
    assertThat(parentResult.errorDetail).isNull();
    ExternalProcessorFilterConfig parentConfig = parentResult.config;
    ConfigOrError<ExternalProcessorFilterOverrideConfig> overrideResult = 
        provider.parseFilterConfigOverride(Any.pack(perRoute), filterContext);
    assertThat(overrideResult.errorDetail).isNull();
    ExternalProcessorFilterOverrideConfig overrideConfig = overrideResult.config;

    ExternalProcessorFilter filter = new ExternalProcessorFilter(FAKE_CONTEXT);
    ExternalProcessorClientInterceptor interceptor = (ExternalProcessorClientInterceptor)
        filter.buildClientInterceptor(parentConfig, overrideConfig, scheduler);

    ExternalProcessorFilterConfig mergedConfig = interceptor.getFilterConfig();
    assertThat(mergedConfig.getFailureModeAllow()).isTrue();
    assertThat(mergedConfig.getExternalProcessor().getGrpcService()).isEqualTo(overrideService);
    assertThat(mergedConfig.getExternalProcessor().getProcessingMode().getRequestBodyMode())
        .isEqualTo(ProcessingMode.BodySendMode.GRPC);
    assertThat(mergedConfig.getExternalProcessor().getRequestAttributesList())
        .containsExactly("attr-over");
  }

  @Test
  public void givenOverrideConfig_whenSomeFieldsOverridden_thenMergedCorrectly() throws Exception {
    ExternalProcessor parentProto = createBaseProto(extProcServerName)
        .setFailureModeAllow(false)
        .addRequestAttributes("attr-parent")
        .build();
    ExtProcPerRoute perRoute = ExtProcPerRoute.newBuilder()
        .setOverrides(ExtProcOverrides.newBuilder()
            .setFailureModeAllow(com.google.protobuf.BoolValue.of(true))
            // requestAttributes NOT set in override
            .build())
        .build();

    ConfigOrError<ExternalProcessorFilterConfig> parentResult = 
        provider.parseFilterConfig(Any.pack(parentProto), filterContext);
    assertThat(parentResult.errorDetail).isNull();
    ExternalProcessorFilterConfig parentConfig = parentResult.config;
    ConfigOrError<ExternalProcessorFilterOverrideConfig> overrideResult = 
        provider.parseFilterConfigOverride(Any.pack(perRoute), filterContext);
    assertThat(overrideResult.errorDetail).isNull();
    ExternalProcessorFilterOverrideConfig overrideConfig = overrideResult.config;

    ExternalProcessorFilter filter = new ExternalProcessorFilter(FAKE_CONTEXT);
    ExternalProcessorClientInterceptor interceptor = (ExternalProcessorClientInterceptor)
        filter.buildClientInterceptor(parentConfig, overrideConfig, scheduler);

    ExternalProcessorFilterConfig mergedConfig = interceptor.getFilterConfig();
    assertThat(mergedConfig.getFailureModeAllow()).isTrue();
    assertThat(mergedConfig.getExternalProcessor().getRequestAttributesList())
        .containsExactly("attr-parent");
  }


  @Test
  public void givenOverrideConfig_whenDisableImmediateResponseOverridden_thenInheritedFromParent()
      throws Exception {
    // disable_immediate_response is NOT in ExtProcOverrides.
    ExternalProcessor parentProto = createBaseProto(extProcServerName)
        .setDisableImmediateResponse(true)
        .build();
    ExtProcPerRoute perRoute = ExtProcPerRoute.newBuilder()
        .setOverrides(ExtProcOverrides.newBuilder().build())
        .build();

    ConfigOrError<ExternalProcessorFilterConfig> parentResult = 
        provider.parseFilterConfig(Any.pack(parentProto), filterContext);
    assertThat(parentResult.errorDetail).isNull();
    ExternalProcessorFilterConfig parentConfig = parentResult.config;
    ConfigOrError<ExternalProcessorFilterOverrideConfig> overrideResult = 
        provider.parseFilterConfigOverride(Any.pack(perRoute), filterContext);
    assertThat(overrideResult.errorDetail).isNull();
    ExternalProcessorFilterOverrideConfig overrideConfig = overrideResult.config;

    ExternalProcessorFilter filter = new ExternalProcessorFilter(FAKE_CONTEXT);
    ExternalProcessorClientInterceptor interceptor = (ExternalProcessorClientInterceptor)
        filter.buildClientInterceptor(parentConfig, overrideConfig, scheduler);

    assertThat(interceptor.getFilterConfig().getDisableImmediateResponse()).isTrue();
  }

  @Test
  public void givenOverrideConfig_whenMutationRulesOverridden_thenInheritedFromParent()
      throws Exception {
    // mutation_rules is NOT in ExtProcOverrides.
    io.envoyproxy.envoy.config.common.mutation_rules.v3.HeaderMutationRules rules = 
        io.envoyproxy.envoy.config.common.mutation_rules.v3.HeaderMutationRules.newBuilder()
            .setDisallowAll(com.google.protobuf.BoolValue.newBuilder().setValue(true).build())
            .build();

    ExternalProcessor parentProto = createBaseProto(extProcServerName)
        .setMutationRules(rules)
        .build();
    ExtProcPerRoute perRoute = ExtProcPerRoute.newBuilder()
        .setOverrides(ExtProcOverrides.newBuilder().build())
        .build();

    ConfigOrError<ExternalProcessorFilterConfig> parentResult = 
        provider.parseFilterConfig(Any.pack(parentProto), filterContext);
    assertThat(parentResult.errorDetail).isNull();
    ExternalProcessorFilterConfig parentConfig = parentResult.config;
    ConfigOrError<ExternalProcessorFilterOverrideConfig> overrideResult = 
        provider.parseFilterConfigOverride(Any.pack(perRoute), filterContext);
    assertThat(overrideResult.errorDetail).isNull();
    ExternalProcessorFilterOverrideConfig overrideConfig = overrideResult.config;

    ExternalProcessorFilter filter = new ExternalProcessorFilter(FAKE_CONTEXT);
    ExternalProcessorClientInterceptor interceptor = (ExternalProcessorClientInterceptor)
        filter.buildClientInterceptor(parentConfig, overrideConfig, scheduler);

    assertThat(interceptor.getFilterConfig().getMutationRulesConfig().get().disallowAll())
        .isTrue();
  }

  @Test
  public void givenOverrideConfig_whenDeferredCloseTimeoutOverridden_thenInheritedFromParent()
      throws Exception {
    // deferred_close_timeout is NOT in ExtProcOverrides.
    ExternalProcessor parentProto = createBaseProto(extProcServerName)
        .setDeferredCloseTimeout(com.google.protobuf.Duration.newBuilder().setSeconds(10).build())
        .build();
    ExtProcPerRoute perRoute = ExtProcPerRoute.newBuilder()
        .setOverrides(ExtProcOverrides.newBuilder().build())
        .build();

    ConfigOrError<ExternalProcessorFilterConfig> parentResult = 
        provider.parseFilterConfig(Any.pack(parentProto), filterContext);
    assertThat(parentResult.errorDetail).isNull();
    ExternalProcessorFilterConfig parentConfig = parentResult.config;
    ConfigOrError<ExternalProcessorFilterOverrideConfig> overrideResult = 
        provider.parseFilterConfigOverride(Any.pack(perRoute), filterContext);
    assertThat(overrideResult.errorDetail).isNull();
    ExternalProcessorFilterOverrideConfig overrideConfig = overrideResult.config;

    ExternalProcessorFilter filter = new ExternalProcessorFilter(FAKE_CONTEXT);
    ExternalProcessorClientInterceptor interceptor = (ExternalProcessorClientInterceptor)
        filter.buildClientInterceptor(parentConfig, overrideConfig, scheduler);

    assertThat(interceptor.getFilterConfig().getDeferredCloseTimeoutNanos())
        .isEqualTo(TimeUnit.SECONDS.toNanos(10));
  }

  // --- Category 2: Client Interceptor & Lifecycle ---

  @Test
  @SuppressWarnings("unchecked")
  public void givenInterceptor_whenCallIntercepted_thenExtProcStubUsesSerializingExecutor()
      throws Exception {
    String uniqueExtProcServerName = InProcessServerBuilder.generateName();
    String uniqueDataPlaneServerName = InProcessServerBuilder.generateName();
    ExternalProcessor proto = ExternalProcessor.newBuilder()
        .setGrpcService(GrpcService.newBuilder()
            .setGoogleGrpc(GrpcService.GoogleGrpc.newBuilder()
                .setTargetUri("in-process:///" + uniqueExtProcServerName)
                .addChannelCredentialsPlugin(Any.newBuilder()
                    .setTypeUrl("type.googleapis.com/envoy.extensions.grpc_service." 
                + "channel_credentials.insecure.v3.InsecureCredentials")
                    .build())
                .build())
            .build())
        .build();
    ConfigOrError<ExternalProcessorFilterConfig> configOrError =
        provider.parseFilterConfig(Any.pack(proto), filterContext);
    assertThat(configOrError.errorDetail).isNull();
    ExternalProcessorFilterConfig filterConfig = configOrError.config;

    // External Processor Server
    ExternalProcessorGrpc.ExternalProcessorImplBase extProcImpl;
    extProcImpl = new ExternalProcessorGrpc.ExternalProcessorImplBase() {
      @Override
      @SuppressWarnings("unchecked")
      public StreamObserver<ProcessingRequest> process(
          StreamObserver<ProcessingResponse> responseObserver) {
        ((ServerCallStreamObserver<ProcessingResponse>) responseObserver).request(100);
        return new StreamObserver<ProcessingRequest>() {
          @Override
          public void onNext(ProcessingRequest request) {
          }

          @Override
          public void onError(Throwable t) {
          }

          @Override
          public void onCompleted() {
            responseObserver.onCompleted();
          }
        };
      }
    };
    grpcCleanup.register(InProcessServerBuilder.forName(uniqueExtProcServerName)
        .addService(extProcImpl)
        .directExecutor()
        .build().start());

    final AtomicReference<Executor> capturedExecutor = new AtomicReference<>();
    CachedChannelManager channelManager = new CachedChannelManager(config -> {
      return grpcCleanup.register(
          InProcessChannelBuilder.forName(uniqueExtProcServerName)
              .directExecutor()
              .intercept(new ClientInterceptor() {
                @Override
                public <ReqT, RespT> ClientCall<ReqT, RespT> interceptCall(
                    MethodDescriptor<ReqT, RespT> method, CallOptions callOptions, Channel next) {
                  if (method.equals(ExternalProcessorGrpc.getProcessMethod())) {
                    capturedExecutor.set(callOptions.getExecutor());
                  }
                  return next.newCall(method, callOptions);
                }
              })
              .build());
    });

    ExternalProcessorClientInterceptor interceptor = new ExternalProcessorClientInterceptor(
        filterConfig, channelManager, scheduler, FAKE_CONTEXT);

    MutableHandlerRegistry uniqueRegistry = new MutableHandlerRegistry();
    grpcCleanup.register(InProcessServerBuilder.forName(uniqueDataPlaneServerName)
        .fallbackHandlerRegistry(uniqueRegistry)
        .directExecutor()
        .build().start());

    final AtomicReference<Executor> dataPlaneCapturedExecutor = new AtomicReference<>();
    ManagedChannel dataPlaneChannel =
        grpcCleanup.register(
            InProcessChannelBuilder.forName(uniqueDataPlaneServerName)
                .directExecutor()
                .intercept(new ClientInterceptor() {
                  @Override
                  public <ReqT, RespT> ClientCall<ReqT, RespT> interceptCall(
                      MethodDescriptor<ReqT, RespT> method,
                      CallOptions callOptions,
                      Channel next) {
                    dataPlaneCapturedExecutor.set(callOptions.getExecutor());
                    return next.newCall(method, callOptions);
                  }
                })
                .build());

    CallOptions callOptions = DEFAULT_CALL_OPTIONS.withExecutor(MoreExecutors.directExecutor());
    ClientCall<String, String> proxyCall =
        interceptCall(interceptor, METHOD_SAY_HELLO, callOptions, dataPlaneChannel);
    proxyCall.start(new ClientCall.Listener<String>() {}, new Metadata());

    assertThat(capturedExecutor.get()).isNotNull();
    assertThat(capturedExecutor.get().getClass().getName()).contains("SerializingExecutor");
    assertThat(dataPlaneCapturedExecutor.get()).isSameInstanceAs(capturedExecutor.get());
    
    proxyCall.cancel("Cleanup", null);
    channelManager.close();
  }

  @Test
  @SuppressWarnings("unchecked")
  public void givenGrpcServiceWithTimeout_whenCallIntercepted_thenExtProcStubHasCorrectDeadline()
      throws Exception {
    String uniqueExtProcServerName = InProcessServerBuilder.generateName();
    String uniqueDataPlaneServerName = InProcessServerBuilder.generateName();
    ExternalProcessor proto = ExternalProcessor.newBuilder()
        .setGrpcService(GrpcService.newBuilder()
            .setGoogleGrpc(GrpcService.GoogleGrpc.newBuilder()
                .setTargetUri("in-process:///" + uniqueExtProcServerName)
                .addChannelCredentialsPlugin(Any.newBuilder()
                    .setTypeUrl("type.googleapis.com/envoy.extensions.grpc_service." 
                + "channel_credentials.insecure.v3.InsecureCredentials")
                    .build())
                .build())
            .setTimeout(com.google.protobuf.Duration.newBuilder().setSeconds(5).build())
            .build())
        .build();
    ConfigOrError<ExternalProcessorFilterConfig> configOrError =
        provider.parseFilterConfig(Any.pack(proto), filterContext);
    assertThat(configOrError.errorDetail).isNull();
    ExternalProcessorFilterConfig filterConfig = configOrError.config;

    // External Processor Server
    ExternalProcessorGrpc.ExternalProcessorImplBase extProcImpl;
    extProcImpl = new ExternalProcessorGrpc.ExternalProcessorImplBase() {
      @Override
      @SuppressWarnings("unchecked")
      public StreamObserver<ProcessingRequest> process(
          StreamObserver<ProcessingResponse> responseObserver) {
        ((ServerCallStreamObserver<ProcessingResponse>) responseObserver).request(100);
        return new StreamObserver<ProcessingRequest>() {
          @Override
          public void onNext(ProcessingRequest request) {
          }

          @Override
          public void onError(Throwable t) {
          }

          @Override
          public void onCompleted() {
            responseObserver.onCompleted();
          }
        };
      }
    };
    grpcCleanup.register(InProcessServerBuilder.forName(uniqueExtProcServerName)
        .addService(extProcImpl)
        .directExecutor()
        .build().start());

    final AtomicReference<Deadline> capturedDeadline = new AtomicReference<>();
    CachedChannelManager channelManager = new CachedChannelManager(config -> {
      return grpcCleanup.register(
          InProcessChannelBuilder.forName(uniqueExtProcServerName)
              .directExecutor()
              .intercept(new ClientInterceptor() {
                @Override
                public <ReqT, RespT> ClientCall<ReqT, RespT> interceptCall(
                    MethodDescriptor<ReqT, RespT> method, CallOptions callOptions, Channel next) {
                  if (method.equals(ExternalProcessorGrpc.getProcessMethod())) {
                    capturedDeadline.set(callOptions.getDeadline());
                  }
                  return next.newCall(method, callOptions);
                }
              })
              .build());
    });

    ExternalProcessorClientInterceptor interceptor = new ExternalProcessorClientInterceptor(
        filterConfig, channelManager, scheduler, FAKE_CONTEXT);

    MutableHandlerRegistry uniqueRegistry = new MutableHandlerRegistry();
    grpcCleanup.register(InProcessServerBuilder.forName(uniqueDataPlaneServerName)
        .fallbackHandlerRegistry(uniqueRegistry)
        .directExecutor()
        .build().start());

    ManagedChannel dataPlaneChannel =
        grpcCleanup.register(
            InProcessChannelBuilder.forName(uniqueDataPlaneServerName).directExecutor().build());

    CallOptions callOptions = DEFAULT_CALL_OPTIONS.withExecutor(MoreExecutors.directExecutor());
    ClientCall<String, String> proxyCall =
        interceptCall(interceptor, METHOD_SAY_HELLO, callOptions, dataPlaneChannel);
    proxyCall.start(new ClientCall.Listener<String>() {}, new Metadata());

    assertThat(capturedDeadline.get()).isNotNull();
    assertThat(capturedDeadline.get().timeRemaining(TimeUnit.SECONDS)).isAtLeast(4);
    
    proxyCall.cancel("Cleanup", null);
    channelManager.close();
  }



  // --- Category 3: Protocol config propagation ---

  @Test
  public void protocolConfig_onHeaders()
      throws Exception {
    String uniqueExtProcServerName = InProcessServerBuilder.generateName();
    String uniqueDataPlaneServerName = dataPlaneServerName;

    final CountDownLatch sidecarLatch = new CountDownLatch(3);
    final List<ProcessingRequest> capturedRequests =
        Collections.synchronizedList(new ArrayList<>());

    ExternalProcessorGrpc.ExternalProcessorImplBase extProcImpl =
        new ExternalProcessorGrpc.ExternalProcessorImplBase() {
          @Override
          public StreamObserver<ProcessingRequest> process(
              final StreamObserver<ProcessingResponse> responseObserver) {
            ((ServerCallStreamObserver<ProcessingResponse>) responseObserver).request(100);
            return new StreamObserver<ProcessingRequest>() {
              @Override
              public void onNext(ProcessingRequest request) {
                capturedRequests.add(request);
                if (request.hasRequestHeaders()) {
                  responseObserver.onNext(ProcessingResponse.newBuilder()
                      .setRequestHeaders(HeadersResponse.newBuilder().build())
                      .build());
                } else if (request.hasRequestBody()) {
                  responseObserver.onNext(ProcessingResponse.newBuilder()
                      .setRequestBody(BodyResponse.newBuilder().build())
                      .build());
                } else if (request.hasResponseHeaders()) {
                  responseObserver.onNext(ProcessingResponse.newBuilder()
                      .setResponseHeaders(HeadersResponse.newBuilder().build())
                      .build());
                }
                sidecarLatch.countDown();
              }

              @Override
              public void onError(Throwable t) {}

              @Override
              public void onCompleted() {
                responseObserver.onCompleted();
              }
            };
          }
        };
    grpcCleanup.register(InProcessServerBuilder.forName(uniqueExtProcServerName)
        .addService(extProcImpl).directExecutor().build().start());

    ExternalProcessor proto = createBaseProto(uniqueExtProcServerName)
        .setProcessingMode(ProcessingMode.newBuilder()
            .setRequestHeaderMode(ProcessingMode.HeaderSendMode.SEND)
            .setRequestBodyMode(ProcessingMode.BodySendMode.GRPC)
            .setResponseHeaderMode(ProcessingMode.HeaderSendMode.SEND)
            .setResponseBodyMode(ProcessingMode.BodySendMode.GRPC)
            .setResponseTrailerMode(ProcessingMode.HeaderSendMode.SEND)
            .build())
        .build();
    ExternalProcessorFilterConfig filterConfig =
        provider.parseFilterConfig(Any.pack(proto), filterContext).config;

    CachedChannelManager channelManager = new CachedChannelManager(config -> {
      return grpcCleanup.register(
          InProcessChannelBuilder.forName(uniqueExtProcServerName).directExecutor().build());
    });
    ExternalProcessorClientInterceptor interceptor = new ExternalProcessorClientInterceptor(
        filterConfig, channelManager, scheduler, FAKE_CONTEXT);

    dataPlaneServiceRegistry.addService(ServerServiceDefinition.builder("test.TestService")
        .addMethod(METHOD_SAY_HELLO, ServerCalls.asyncUnaryCall((request, responseObserver) -> {
          responseObserver.onNext("Hello");
          responseObserver.onCompleted();
        })).build());
    ManagedChannel dataPlaneChannel =
        grpcCleanup.register(
            InProcessChannelBuilder.forName(uniqueDataPlaneServerName).directExecutor().build());

    ClientCall<String, String> proxyCall =
        interceptCall(interceptor, 
            METHOD_SAY_HELLO,
            DEFAULT_CALL_OPTIONS.withExecutor(MoreExecutors.directExecutor()),
            dataPlaneChannel);
    proxyCall.start(new ClientCall.Listener<String>() {}, new Metadata());

    proxyCall.request(1);
    proxyCall.sendMessage("test");
    proxyCall.halfClose();

    assertThat(sidecarLatch.await(5, TimeUnit.SECONDS)).isTrue();
    
    assertThat(capturedRequests.size()).isAtLeast(2);
    
    // First request (RequestHeaders) should have protocol_config
    ProcessingRequest firstReq = capturedRequests.get(0);
    assertThat(firstReq.hasRequestHeaders()).isTrue();
    assertThat(firstReq.hasProtocolConfig()).isTrue();
    assertThat(firstReq.getProtocolConfig().getRequestBodyMode())
        .isEqualTo(ProcessingMode.BodySendMode.GRPC);
    assertThat(firstReq.getProtocolConfig().getResponseBodyMode())
        .isEqualTo(ProcessingMode.BodySendMode.GRPC);
    
    // Subsequent requests should NOT have protocol_config
    for (int i = 1; i < capturedRequests.size(); i++) {
      assertThat(capturedRequests.get(i).hasProtocolConfig()).isFalse();
    }

    proxyCall.cancel("Cleanup", null);
    channelManager.close();
  }

  @Test
  public void protocolConfig_onBody()
      throws Exception {
    String uniqueExtProcServerName = InProcessServerBuilder.generateName();
    String uniqueDataPlaneServerName = dataPlaneServerName;

    final CountDownLatch sidecarLatch = new CountDownLatch(2);
    final List<ProcessingRequest> capturedRequests =
        Collections.synchronizedList(new ArrayList<>());

    ExternalProcessorGrpc.ExternalProcessorImplBase extProcImpl =
        new ExternalProcessorGrpc.ExternalProcessorImplBase() {
          @Override
          public StreamObserver<ProcessingRequest> process(
              final StreamObserver<ProcessingResponse> responseObserver) {
            ((ServerCallStreamObserver<ProcessingResponse>) responseObserver).request(100);
            return new StreamObserver<ProcessingRequest>() {
              @Override
              public void onNext(ProcessingRequest request) {
                capturedRequests.add(request);
                if (request.hasRequestBody()) {
                  responseObserver.onNext(ProcessingResponse.newBuilder()
                      .setRequestBody(BodyResponse.newBuilder().build())
                      .build());
                } else if (request.hasResponseHeaders()) {
                  responseObserver.onNext(ProcessingResponse.newBuilder()
                      .setResponseHeaders(HeadersResponse.newBuilder().build())
                      .build());
                }
                sidecarLatch.countDown();
              }

              @Override
              public void onError(Throwable t) {}

              @Override
              public void onCompleted() {
                responseObserver.onCompleted();
              }
            };
          }
        };
    grpcCleanup.register(InProcessServerBuilder.forName(uniqueExtProcServerName)
        .addService(extProcImpl).directExecutor().build().start());

    ExternalProcessor proto = createBaseProto(uniqueExtProcServerName)
        .setProcessingMode(ProcessingMode.newBuilder()
            .setRequestHeaderMode(ProcessingMode.HeaderSendMode.SKIP)
            .setRequestBodyMode(ProcessingMode.BodySendMode.GRPC)
            .setResponseHeaderMode(ProcessingMode.HeaderSendMode.SEND)
            .setResponseBodyMode(ProcessingMode.BodySendMode.GRPC)
            .setResponseTrailerMode(ProcessingMode.HeaderSendMode.SEND)
            .build())
        .build();
    ExternalProcessorFilterConfig filterConfig =
        provider.parseFilterConfig(Any.pack(proto), filterContext).config;

    CachedChannelManager channelManager = new CachedChannelManager(config -> {
      return grpcCleanup.register(
          InProcessChannelBuilder.forName(uniqueExtProcServerName).directExecutor().build());
    });
    ExternalProcessorClientInterceptor interceptor = new ExternalProcessorClientInterceptor(
        filterConfig, channelManager, scheduler, FAKE_CONTEXT);

    dataPlaneServiceRegistry.addService(ServerServiceDefinition.builder("test.TestService")
        .addMethod(METHOD_SAY_HELLO, ServerCalls.asyncUnaryCall((request, responseObserver) -> {
          responseObserver.onNext("Hello");
          responseObserver.onCompleted();
        })).build());
    ManagedChannel dataPlaneChannel =
        grpcCleanup.register(
            InProcessChannelBuilder.forName(uniqueDataPlaneServerName).directExecutor().build());

    ClientCall<String, String> proxyCall =
        interceptCall(interceptor, 
            METHOD_SAY_HELLO,
            DEFAULT_CALL_OPTIONS.withExecutor(MoreExecutors.directExecutor()),
            dataPlaneChannel);
    proxyCall.start(new ClientCall.Listener<String>() {}, new Metadata());

    proxyCall.request(1);
    proxyCall.sendMessage("test");
    proxyCall.halfClose();

    assertThat(sidecarLatch.await(5, TimeUnit.SECONDS)).isTrue();
    
    assertThat(capturedRequests.size()).isAtLeast(1);
    
    // First request should be RequestBody and should have protocol_config
    ProcessingRequest firstReq = capturedRequests.get(0);
    assertThat(firstReq.hasRequestBody()).isTrue();
    assertThat(firstReq.hasProtocolConfig()).isTrue();
    assertThat(firstReq.getProtocolConfig().getRequestBodyMode())
        .isEqualTo(ProcessingMode.BodySendMode.GRPC);
    assertThat(firstReq.getProtocolConfig().getResponseBodyMode())
        .isEqualTo(ProcessingMode.BodySendMode.GRPC);
    
    // Subsequent requests should NOT have protocol_config
    for (int i = 1; i < capturedRequests.size(); i++) {
      assertThat(capturedRequests.get(i).hasProtocolConfig()).isFalse();
    }

    proxyCall.cancel("Cleanup", null);
    channelManager.close();
  }

  @Test
  public void protocolConfig_onResponseHeaders()
      throws Exception {
    String uniqueExtProcServerName = InProcessServerBuilder.generateName();
    String uniqueDataPlaneServerName = dataPlaneServerName;

    final CountDownLatch sidecarLatch = new CountDownLatch(2);
    final List<ProcessingRequest> capturedRequests =
        Collections.synchronizedList(new ArrayList<>());

    ExternalProcessorGrpc.ExternalProcessorImplBase extProcImpl =
        new ExternalProcessorGrpc.ExternalProcessorImplBase() {
          @Override
          public StreamObserver<ProcessingRequest> process(
              final StreamObserver<ProcessingResponse> responseObserver) {
            ((ServerCallStreamObserver<ProcessingResponse>) responseObserver).request(100);
            return new StreamObserver<ProcessingRequest>() {
              @Override
              public void onNext(ProcessingRequest request) {
                capturedRequests.add(request);
                if (request.hasResponseHeaders()) {
                  responseObserver.onNext(ProcessingResponse.newBuilder()
                      .setResponseHeaders(HeadersResponse.newBuilder().build())
                      .build());
                } else if (request.hasResponseBody()) {
                  responseObserver.onNext(ProcessingResponse.newBuilder()
                      .setResponseBody(BodyResponse.newBuilder().build())
                      .build());
                }
                sidecarLatch.countDown();
              }

              @Override
              public void onError(Throwable t) {}

              @Override
              public void onCompleted() {
                responseObserver.onCompleted();
              }
            };
          }
        };
    grpcCleanup.register(InProcessServerBuilder.forName(uniqueExtProcServerName)
        .addService(extProcImpl).directExecutor().build().start());

    ExternalProcessor proto = createBaseProto(uniqueExtProcServerName)
        .setProcessingMode(ProcessingMode.newBuilder()
            .setRequestHeaderMode(ProcessingMode.HeaderSendMode.SKIP)
            .setRequestBodyMode(ProcessingMode.BodySendMode.NONE)
            .setResponseHeaderMode(ProcessingMode.HeaderSendMode.SEND)
            .setResponseBodyMode(ProcessingMode.BodySendMode.GRPC)
            .setResponseTrailerMode(ProcessingMode.HeaderSendMode.SEND)
            .build())
        .build();
    ExternalProcessorFilterConfig filterConfig =
        provider.parseFilterConfig(Any.pack(proto), filterContext).config;

    CachedChannelManager channelManager = new CachedChannelManager(config -> {
      return grpcCleanup.register(
          InProcessChannelBuilder.forName(uniqueExtProcServerName).directExecutor().build());
    });
    ExternalProcessorClientInterceptor interceptor = new ExternalProcessorClientInterceptor(
        filterConfig, channelManager, scheduler, FAKE_CONTEXT);

    dataPlaneServiceRegistry.addService(ServerServiceDefinition.builder("test.TestService")
        .addMethod(METHOD_SAY_HELLO, ServerCalls.asyncUnaryCall((request, responseObserver) -> {
          responseObserver.onNext("Hello");
          responseObserver.onCompleted();
        })).build());
    ManagedChannel dataPlaneChannel =
        grpcCleanup.register(
            InProcessChannelBuilder.forName(uniqueDataPlaneServerName).directExecutor().build());

    ClientCall<String, String> proxyCall =
        interceptCall(interceptor, 
            METHOD_SAY_HELLO,
            DEFAULT_CALL_OPTIONS.withExecutor(MoreExecutors.directExecutor()),
            dataPlaneChannel);
    proxyCall.start(new ClientCall.Listener<String>() {}, new Metadata());

    proxyCall.request(1);
    proxyCall.sendMessage("test");
    proxyCall.halfClose();

    assertThat(sidecarLatch.await(5, TimeUnit.SECONDS)).isTrue();
    
    assertThat(capturedRequests.size()).isAtLeast(1);
    
    // First request should be ResponseHeaders and should have protocol_config
    ProcessingRequest firstReq = capturedRequests.get(0);
    assertThat(firstReq.hasResponseHeaders()).isTrue();
    assertThat(firstReq.hasProtocolConfig()).isTrue();
    assertThat(firstReq.getProtocolConfig().getRequestBodyMode())
        .isEqualTo(ProcessingMode.BodySendMode.NONE);
    assertThat(firstReq.getProtocolConfig().getResponseBodyMode())
        .isEqualTo(ProcessingMode.BodySendMode.GRPC);
    
    // Subsequent requests should NOT have protocol_config
    for (int i = 1; i < capturedRequests.size(); i++) {
      assertThat(capturedRequests.get(i).hasProtocolConfig()).isFalse();
    }

    proxyCall.cancel("Cleanup", null);
    channelManager.close();
  }

  @Test
  public void protocolConfig_onResponseBody()
      throws Exception {
    String uniqueExtProcServerName = InProcessServerBuilder.generateName();
    String uniqueDataPlaneServerName = dataPlaneServerName;

    final CountDownLatch sidecarLatch = new CountDownLatch(1);
    final List<ProcessingRequest> capturedRequests =
        Collections.synchronizedList(new ArrayList<>());

    ExternalProcessorGrpc.ExternalProcessorImplBase extProcImpl =
        new ExternalProcessorGrpc.ExternalProcessorImplBase() {
          @Override
          public StreamObserver<ProcessingRequest> process(
              final StreamObserver<ProcessingResponse> responseObserver) {
            ((ServerCallStreamObserver<ProcessingResponse>) responseObserver).request(100);
            return new StreamObserver<ProcessingRequest>() {
              @Override
              public void onNext(ProcessingRequest request) {
                capturedRequests.add(request);
                if (request.hasResponseBody()) {
                  responseObserver.onNext(ProcessingResponse.newBuilder()
                      .setResponseBody(BodyResponse.newBuilder().build())
                      .build());
                }
                sidecarLatch.countDown();
              }

              @Override
              public void onError(Throwable t) {}

              @Override
              public void onCompleted() {
                responseObserver.onCompleted();
              }
            };
          }
        };
    grpcCleanup.register(InProcessServerBuilder.forName(uniqueExtProcServerName)
        .addService(extProcImpl).directExecutor().build().start());

    ExternalProcessor proto = createBaseProto(uniqueExtProcServerName)
        .setProcessingMode(ProcessingMode.newBuilder()
            .setRequestHeaderMode(ProcessingMode.HeaderSendMode.SKIP)
            .setRequestBodyMode(ProcessingMode.BodySendMode.NONE)
            .setResponseHeaderMode(ProcessingMode.HeaderSendMode.SKIP)
            .setResponseBodyMode(ProcessingMode.BodySendMode.GRPC)
            .setResponseTrailerMode(ProcessingMode.HeaderSendMode.SEND)
            .build())
        .build();
    ExternalProcessorFilterConfig filterConfig =
        provider.parseFilterConfig(Any.pack(proto), filterContext).config;

    CachedChannelManager channelManager = new CachedChannelManager(config -> {
      return grpcCleanup.register(
          InProcessChannelBuilder.forName(uniqueExtProcServerName).directExecutor().build());
    });
    ExternalProcessorClientInterceptor interceptor = new ExternalProcessorClientInterceptor(
        filterConfig, channelManager, scheduler, FAKE_CONTEXT);

    dataPlaneServiceRegistry.addService(ServerServiceDefinition.builder("test.TestService")
        .addMethod(METHOD_SAY_HELLO, ServerCalls.asyncUnaryCall((request, responseObserver) -> {
          responseObserver.onNext("Hello");
          responseObserver.onCompleted();
        })).build());
    ManagedChannel dataPlaneChannel =
        grpcCleanup.register(
            InProcessChannelBuilder.forName(uniqueDataPlaneServerName).directExecutor().build());

    ClientCall<String, String> proxyCall =
        interceptCall(interceptor, 
            METHOD_SAY_HELLO,
            DEFAULT_CALL_OPTIONS.withExecutor(MoreExecutors.directExecutor()),
            dataPlaneChannel);
    proxyCall.start(new ClientCall.Listener<String>() {}, new Metadata());

    proxyCall.request(1);
    proxyCall.sendMessage("test");
    proxyCall.halfClose();

    assertThat(sidecarLatch.await(5, TimeUnit.SECONDS)).isTrue();
    
    assertThat(capturedRequests.size()).isAtLeast(1);
    
    // First request should be ResponseBody and should have protocol_config
    ProcessingRequest firstReq = capturedRequests.get(0);
    assertThat(firstReq.hasResponseBody()).isTrue();
    assertThat(firstReq.hasProtocolConfig()).isTrue();
    assertThat(firstReq.getProtocolConfig().getRequestBodyMode())
        .isEqualTo(ProcessingMode.BodySendMode.NONE);
    assertThat(firstReq.getProtocolConfig().getResponseBodyMode())
        .isEqualTo(ProcessingMode.BodySendMode.GRPC);
    
    // Subsequent requests should NOT have protocol_config
    for (int i = 1; i < capturedRequests.size(); i++) {
      assertThat(capturedRequests.get(i).hasProtocolConfig()).isFalse();
    }

    proxyCall.cancel("Cleanup", null);
    channelManager.close();
  }

  @Test
  public void protocolConfig_onResponseTrailers()
      throws Exception {
    String uniqueExtProcServerName = InProcessServerBuilder.generateName();
    String uniqueDataPlaneServerName = dataPlaneServerName;

    final CountDownLatch sidecarLatch = new CountDownLatch(1);
    final List<ProcessingRequest> capturedRequests =
        Collections.synchronizedList(new ArrayList<>());

    ExternalProcessorGrpc.ExternalProcessorImplBase extProcImpl =
        new ExternalProcessorGrpc.ExternalProcessorImplBase() {
          @Override
          public StreamObserver<ProcessingRequest> process(
              final StreamObserver<ProcessingResponse> responseObserver) {
            ((ServerCallStreamObserver<ProcessingResponse>) responseObserver).request(100);
            return new StreamObserver<ProcessingRequest>() {
              @Override
              public void onNext(ProcessingRequest request) {
                capturedRequests.add(request);
                if (request.hasResponseTrailers()) {
                  responseObserver.onNext(ProcessingResponse.newBuilder()
                      .setResponseTrailers(TrailersResponse.newBuilder().build())
                      .build());
                }
                sidecarLatch.countDown();
              }

              @Override
              public void onError(Throwable t) {}

              @Override
              public void onCompleted() {
                responseObserver.onCompleted();
              }
            };
          }
        };
    grpcCleanup.register(InProcessServerBuilder.forName(uniqueExtProcServerName)
        .addService(extProcImpl).directExecutor().build().start());

    ExternalProcessor proto = createBaseProto(uniqueExtProcServerName)
        .setProcessingMode(ProcessingMode.newBuilder()
            .setRequestHeaderMode(ProcessingMode.HeaderSendMode.SKIP)
            .setRequestBodyMode(ProcessingMode.BodySendMode.NONE)
            .setResponseHeaderMode(ProcessingMode.HeaderSendMode.SKIP)
            .setResponseBodyMode(ProcessingMode.BodySendMode.NONE)
            .setResponseTrailerMode(ProcessingMode.HeaderSendMode.SEND)
            .build())
        .build();
    ExternalProcessorFilterConfig filterConfig =
        provider.parseFilterConfig(Any.pack(proto), filterContext).config;

    CachedChannelManager channelManager = new CachedChannelManager(config -> {
      return grpcCleanup.register(
          InProcessChannelBuilder.forName(uniqueExtProcServerName).directExecutor().build());
    });
    ExternalProcessorClientInterceptor interceptor = new ExternalProcessorClientInterceptor(
        filterConfig, channelManager, scheduler, FAKE_CONTEXT);

    dataPlaneServiceRegistry.addService(ServerServiceDefinition.builder("test.TestService")
        .addMethod(METHOD_SAY_HELLO, ServerCalls.asyncUnaryCall((request, responseObserver) -> {
          responseObserver.onNext("Hello");
          responseObserver.onCompleted();
        })).build());
    ManagedChannel dataPlaneChannel =
        grpcCleanup.register(
            InProcessChannelBuilder.forName(uniqueDataPlaneServerName).directExecutor().build());

    ClientCall<String, String> proxyCall =
        interceptCall(interceptor, 
            METHOD_SAY_HELLO,
            DEFAULT_CALL_OPTIONS.withExecutor(MoreExecutors.directExecutor()),
            dataPlaneChannel);
    proxyCall.start(new ClientCall.Listener<String>() {}, new Metadata());

    proxyCall.request(1);
    proxyCall.sendMessage("test");
    proxyCall.halfClose();

    assertThat(sidecarLatch.await(5, TimeUnit.SECONDS)).isTrue();
    
    assertThat(capturedRequests.size()).isAtLeast(1);
    
    // First request should be ResponseTrailers and should have protocol_config
    ProcessingRequest firstReq = capturedRequests.get(0);
    assertThat(firstReq.hasResponseTrailers()).isTrue();
    assertThat(firstReq.hasProtocolConfig()).isTrue();
    assertThat(firstReq.getProtocolConfig().getRequestBodyMode())
        .isEqualTo(ProcessingMode.BodySendMode.NONE);
    assertThat(firstReq.getProtocolConfig().getResponseBodyMode())
        .isEqualTo(ProcessingMode.BodySendMode.NONE);
    
    // Subsequent requests should NOT have protocol_config
    for (int i = 1; i < capturedRequests.size(); i++) {
      assertThat(capturedRequests.get(i).hasProtocolConfig()).isFalse();
    }

    proxyCall.cancel("Cleanup", null);
    channelManager.close();
  }

  // --- Category 4: GrpcService Initial Metadata ---

  @Test
  public void givenGrpcServiceWithInitialMetadata_whenCallIntercepted_thenSendsMetadata()
      throws Exception {
    String uniqueExtProcServerName = InProcessServerBuilder.generateName();
    String uniqueDataPlaneServerName = dataPlaneServerName;

    ExternalProcessor proto = createBaseProto(uniqueExtProcServerName)
        .setGrpcService(GrpcService.newBuilder()
            .setGoogleGrpc(GrpcService.GoogleGrpc.newBuilder()
                .setTargetUri("in-process:///" + uniqueExtProcServerName)
                .addChannelCredentialsPlugin(Any.newBuilder()
                    .setTypeUrl("type.googleapis.com/envoy.extensions.grpc_service."
                        + "channel_credentials.insecure.v3.InsecureCredentials")
                    .build())
                .build())
            .addInitialMetadata(io.envoyproxy.envoy.config.core.v3.HeaderValue.newBuilder()
                .setKey("x-init-key").setValue("init-val").build())
            .addInitialMetadata(
                io.envoyproxy.envoy.config.core.v3.HeaderValue.newBuilder()
                    .setKey("x-bin-key-bin")
                    .setRawValue(ByteString.copyFrom(new byte[] {1, 2, 3}))
                    .build())
            .build())
        .build();

    ConfigOrError<ExternalProcessorFilterConfig> configOrError =
        provider.parseFilterConfig(Any.pack(proto), filterContext);
    assertThat(configOrError.errorDetail).isNull();
    ExternalProcessorFilterConfig filterConfig = configOrError.config;

    // External Processor Server
    final AtomicReference<Metadata> capturedHeaders = new AtomicReference<>();
    ExternalProcessorGrpc.ExternalProcessorImplBase extProcImpl =
        new ExternalProcessorGrpc.ExternalProcessorImplBase() {
          @Override
          @SuppressWarnings("unchecked")
          public StreamObserver<ProcessingRequest> process(
              StreamObserver<ProcessingResponse> responseObserver) {
            ((ServerCallStreamObserver<ProcessingResponse>) responseObserver).request(100);
            return new StreamObserver<ProcessingRequest>() {
              @Override
              public void onNext(ProcessingRequest request) {}

              @Override
              public void onError(Throwable t) {}

              @Override
              public void onCompleted() {
                responseObserver.onCompleted();
              }
            };
          }
        };

    ServerServiceDefinition interceptedExtProc = ServerInterceptors.intercept(
        extProcImpl,
        new ServerInterceptor() {
          @Override
          public <ReqT, RespT> ServerCall.Listener<ReqT> interceptCall(
              ServerCall<ReqT, RespT> call, Metadata headers, ServerCallHandler<ReqT, RespT> next) {
            capturedHeaders.set(headers);
            return next.startCall(call, headers);
          }
        });

    grpcCleanup.register(InProcessServerBuilder.forName(uniqueExtProcServerName)
        .addService(interceptedExtProc)
        .directExecutor()
        .build().start());

    CachedChannelManager channelManager = new CachedChannelManager(config -> {
      return grpcCleanup.register(
          InProcessChannelBuilder.forName(uniqueExtProcServerName).directExecutor().build());
    });

    ExternalProcessorClientInterceptor interceptor = new ExternalProcessorClientInterceptor(
        filterConfig, channelManager, scheduler, FAKE_CONTEXT);

    ManagedChannel dataPlaneChannel =
        grpcCleanup.register(
            InProcessChannelBuilder.forName(uniqueDataPlaneServerName).directExecutor().build());

    CallOptions callOptions = DEFAULT_CALL_OPTIONS.withExecutor(MoreExecutors.directExecutor());
    ClientCall<String, String> proxyCall =
        interceptCall(interceptor, METHOD_SAY_HELLO, callOptions, dataPlaneChannel);
    proxyCall.start(new ClientCall.Listener<String>() {}, new Metadata());

    assertThat(capturedHeaders.get()).isNotNull();
    assertThat(
            capturedHeaders
                .get()
                .get(Metadata.Key.of("x-init-key", Metadata.ASCII_STRING_MARSHALLER)))
        .isEqualTo("init-val");
    assertThat(
            capturedHeaders
                .get()
                .get(Metadata.Key.of("x-bin-key-bin", Metadata.BINARY_BYTE_MARSHALLER)))
        .isEqualTo(new byte[] {1, 2, 3});

    proxyCall.cancel("Cleanup", null);
    channelManager.close();
  }

  // --- Category 5: Request attributes propagation ---

  @Test
  public void requestAttributes_onHeaders()
      throws Exception {
    String uniqueExtProcServerName = InProcessServerBuilder.generateName();
    String uniqueDataPlaneServerName = dataPlaneServerName;

    ExternalProcessor proto = createBaseProto(uniqueExtProcServerName)
        .setProcessingMode(ProcessingMode.newBuilder()
            .setRequestHeaderMode(ProcessingMode.HeaderSendMode.SEND)
            .setRequestBodyMode(ProcessingMode.BodySendMode.GRPC)
            .setResponseHeaderMode(ProcessingMode.HeaderSendMode.SKIP)
            .setResponseBodyMode(ProcessingMode.BodySendMode.NONE)
            .setResponseTrailerMode(ProcessingMode.HeaderSendMode.SKIP)
            .build())
        .addRequestAttributes("request.path")
        .addRequestAttributes("request.host")
        .build();

    final CountDownLatch sidecarLatch = new CountDownLatch(2);
    final List<ProcessingRequest> capturedRequests =
        Collections.synchronizedList(new ArrayList<>());

    ExternalProcessorGrpc.ExternalProcessorImplBase extProcImpl =
        new ExternalProcessorGrpc.ExternalProcessorImplBase() {
          @Override
          public StreamObserver<ProcessingRequest> process(
              StreamObserver<ProcessingResponse> responseObserver) {
            return new StreamObserver<ProcessingRequest>() {
              @Override
              public void onNext(ProcessingRequest request) {
                capturedRequests.add(request);
                if (request.hasRequestHeaders()) {
                  responseObserver.onNext(ProcessingResponse.newBuilder()
                      .setRequestHeaders(HeadersResponse.newBuilder().build())
                      .build());
                } else if (request.hasRequestBody()) {
                  responseObserver.onNext(ProcessingResponse.newBuilder()
                      .setRequestBody(BodyResponse.newBuilder().build())
                      .build());
                }
                sidecarLatch.countDown();
              }

              @Override
              public void onError(Throwable t) {}

              @Override
              public void onCompleted() {
                responseObserver.onCompleted();
              }
            };
          }
        };

    grpcCleanup.register(InProcessServerBuilder.forName(uniqueExtProcServerName)
        .addService(extProcImpl)
        .directExecutor()
        .build().start());

    ExternalProcessorFilterConfig filterConfig =
        provider.parseFilterConfig(Any.pack(proto), filterContext).config;

    CachedChannelManager channelManager = new CachedChannelManager(config -> {
      return grpcCleanup.register(
          InProcessChannelBuilder.forName(uniqueExtProcServerName).directExecutor().build());
    });
    ExternalProcessorClientInterceptor interceptor = new ExternalProcessorClientInterceptor(
        filterConfig, channelManager, scheduler, FAKE_CONTEXT);

    dataPlaneServiceRegistry.addService(ServerServiceDefinition.builder("test.TestService")
        .addMethod(METHOD_SAY_HELLO, ServerCalls.asyncUnaryCall((request, responseObserver) -> {
          responseObserver.onNext("Hello");
          responseObserver.onCompleted();
        })).build());

    ManagedChannel dataPlaneChannel = grpcCleanup.register(
        InProcessChannelBuilder.forName(uniqueDataPlaneServerName).directExecutor().build());

    ClientCall<String, String> proxyCall =
        interceptCall(interceptor, 
            METHOD_SAY_HELLO,
            DEFAULT_CALL_OPTIONS.withExecutor(MoreExecutors.directExecutor()),
            dataPlaneChannel);

    proxyCall.start(new ClientCall.Listener<String>() {}, new Metadata());
    proxyCall.request(1);
    proxyCall.sendMessage("test");
    proxyCall.halfClose();

    assertThat(sidecarLatch.await(5, TimeUnit.SECONDS)).isTrue();
    assertThat(capturedRequests.size()).isAtLeast(2);

    // First request should be RequestHeaders and should have attributes
    ProcessingRequest firstReq = capturedRequests.get(0);
    assertThat(firstReq.hasRequestHeaders()).isTrue();
    assertThat(firstReq.getAttributesCount()).isGreaterThan(0);
    com.google.protobuf.Struct pathAttr = firstReq.getAttributesMap().get("request.path");
    assertThat(pathAttr.getFieldsOrThrow("").getStringValue())
        .isEqualTo("/test.TestService/SayHello");
    com.google.protobuf.Struct hostAttr = firstReq.getAttributesMap().get("request.host");
    assertThat(hostAttr.getFieldsOrThrow("").getStringValue())
        .isEqualTo(dataPlaneChannel.authority());

    // Subsequent requests should NOT have attributes
    for (int i = 1; i < capturedRequests.size(); i++) {
      assertThat(capturedRequests.get(i).getAttributesCount()).isEqualTo(0);
    }

    proxyCall.cancel("Cleanup", null);
    channelManager.close();
  }

  @Test
  public void requestAttributes_onBody()
      throws Exception {
    String uniqueExtProcServerName = InProcessServerBuilder.generateName();
    String uniqueDataPlaneServerName = dataPlaneServerName;

    ExternalProcessor proto = createBaseProto(uniqueExtProcServerName)
        .setProcessingMode(ProcessingMode.newBuilder()
            .setRequestHeaderMode(ProcessingMode.HeaderSendMode.SKIP)
            .setRequestBodyMode(ProcessingMode.BodySendMode.GRPC)
            .setResponseHeaderMode(ProcessingMode.HeaderSendMode.SKIP)
            .setResponseBodyMode(ProcessingMode.BodySendMode.NONE)
            .setResponseTrailerMode(ProcessingMode.HeaderSendMode.SKIP)
            .build())
        .addRequestAttributes("request.path")
        .addRequestAttributes("request.host")
        .build();

    final CountDownLatch sidecarLatch = new CountDownLatch(1);
    final List<ProcessingRequest> capturedRequests =
        Collections.synchronizedList(new ArrayList<>());

    ExternalProcessorGrpc.ExternalProcessorImplBase extProcImpl =
        new ExternalProcessorGrpc.ExternalProcessorImplBase() {
          @Override
          public StreamObserver<ProcessingRequest> process(
              StreamObserver<ProcessingResponse> responseObserver) {
            return new StreamObserver<ProcessingRequest>() {
              @Override
              public void onNext(ProcessingRequest request) {
                capturedRequests.add(request);
                if (request.hasRequestBody()) {
                  responseObserver.onNext(ProcessingResponse.newBuilder()
                      .setRequestBody(BodyResponse.newBuilder().build())
                      .build());
                }
                sidecarLatch.countDown();
              }

              @Override
              public void onError(Throwable t) {}

              @Override
              public void onCompleted() {
                responseObserver.onCompleted();
              }
            };
          }
        };

    grpcCleanup.register(InProcessServerBuilder.forName(uniqueExtProcServerName)
        .addService(extProcImpl)
        .directExecutor()
        .build().start());

    ExternalProcessorFilterConfig filterConfig =
        provider.parseFilterConfig(Any.pack(proto), filterContext).config;

    CachedChannelManager channelManager = new CachedChannelManager(config -> {
      return grpcCleanup.register(
          InProcessChannelBuilder.forName(uniqueExtProcServerName).directExecutor().build());
    });
    ExternalProcessorClientInterceptor interceptor = new ExternalProcessorClientInterceptor(
        filterConfig, channelManager, scheduler, FAKE_CONTEXT);

    dataPlaneServiceRegistry.addService(ServerServiceDefinition.builder("test.TestService")
        .addMethod(METHOD_SAY_HELLO, ServerCalls.asyncUnaryCall((request, responseObserver) -> {
          responseObserver.onNext("Hello");
          responseObserver.onCompleted();
        })).build());

    ManagedChannel dataPlaneChannel = grpcCleanup.register(
        InProcessChannelBuilder.forName(uniqueDataPlaneServerName).directExecutor().build());

    ClientCall<String, String> proxyCall =
        interceptCall(interceptor, 
            METHOD_SAY_HELLO,
            DEFAULT_CALL_OPTIONS.withExecutor(MoreExecutors.directExecutor()),
            dataPlaneChannel);

    proxyCall.start(new ClientCall.Listener<String>() {}, new Metadata());
    proxyCall.request(1);
    proxyCall.sendMessage("test");
    proxyCall.halfClose();

    assertThat(sidecarLatch.await(5, TimeUnit.SECONDS)).isTrue();
    assertThat(capturedRequests.size()).isAtLeast(1);

    // First request should be RequestBody and should have attributes
    ProcessingRequest firstReq = capturedRequests.get(0);
    assertThat(firstReq.hasRequestBody()).isTrue();
    assertThat(firstReq.getAttributesCount()).isGreaterThan(0);
    com.google.protobuf.Struct pathAttr = firstReq.getAttributesMap().get("request.path");
    assertThat(pathAttr.getFieldsOrThrow("").getStringValue())
        .isEqualTo("/test.TestService/SayHello");
    com.google.protobuf.Struct hostAttr = firstReq.getAttributesMap().get("request.host");
    assertThat(hostAttr.getFieldsOrThrow("").getStringValue())
        .isEqualTo(dataPlaneChannel.authority());

    // Subsequent requests should NOT have attributes
    for (int i = 1; i < capturedRequests.size(); i++) {
      assertThat(capturedRequests.get(i).getAttributesCount()).isEqualTo(0);
    }

    proxyCall.cancel("Cleanup", null);
    channelManager.close();
  }

  @Test
  public void requestAttributes_notSent()
      throws Exception {
    String uniqueExtProcServerName = InProcessServerBuilder.generateName();
    String uniqueDataPlaneServerName = dataPlaneServerName;

    ExternalProcessor proto = createBaseProto(uniqueExtProcServerName)
        .setProcessingMode(ProcessingMode.newBuilder()
            .setRequestHeaderMode(ProcessingMode.HeaderSendMode.SKIP)
            .setRequestBodyMode(ProcessingMode.BodySendMode.NONE)
            .setResponseHeaderMode(ProcessingMode.HeaderSendMode.SEND)
            .setResponseBodyMode(ProcessingMode.BodySendMode.NONE)
            .setResponseTrailerMode(ProcessingMode.HeaderSendMode.SKIP)
            .build())
        .addRequestAttributes("request.path")
        .addRequestAttributes("request.host")
        .build();

    final CountDownLatch sidecarLatch = new CountDownLatch(1);
    final List<ProcessingRequest> capturedRequests =
        Collections.synchronizedList(new ArrayList<>());

    ExternalProcessorGrpc.ExternalProcessorImplBase extProcImpl =
        new ExternalProcessorGrpc.ExternalProcessorImplBase() {
          @Override
          public StreamObserver<ProcessingRequest> process(
              StreamObserver<ProcessingResponse> responseObserver) {
            return new StreamObserver<ProcessingRequest>() {
              @Override
              public void onNext(ProcessingRequest request) {
                capturedRequests.add(request);
                if (request.hasResponseHeaders()) {
                  responseObserver.onNext(ProcessingResponse.newBuilder()
                      .setResponseHeaders(HeadersResponse.newBuilder().build())
                      .build());
                }
                sidecarLatch.countDown();
              }

              @Override
              public void onError(Throwable t) {}

              @Override
              public void onCompleted() {
                responseObserver.onCompleted();
              }
            };
          }
        };

    grpcCleanup.register(InProcessServerBuilder.forName(uniqueExtProcServerName)
        .addService(extProcImpl)
        .directExecutor()
        .build().start());

    ExternalProcessorFilterConfig filterConfig =
        provider.parseFilterConfig(Any.pack(proto), filterContext).config;

    CachedChannelManager channelManager = new CachedChannelManager(config -> {
      return grpcCleanup.register(
          InProcessChannelBuilder.forName(uniqueExtProcServerName).directExecutor().build());
    });
    ExternalProcessorClientInterceptor interceptor = new ExternalProcessorClientInterceptor(
        filterConfig, channelManager, scheduler, FAKE_CONTEXT);

    dataPlaneServiceRegistry.addService(ServerServiceDefinition.builder("test.TestService")
        .addMethod(METHOD_SAY_HELLO, ServerCalls.asyncUnaryCall((request, responseObserver) -> {
          responseObserver.onNext("Hello");
          responseObserver.onCompleted();
        })).build());

    ManagedChannel dataPlaneChannel = grpcCleanup.register(
        InProcessChannelBuilder.forName(uniqueDataPlaneServerName).directExecutor().build());

    ClientCall<String, String> proxyCall =
        interceptCall(interceptor, 
            METHOD_SAY_HELLO,
            DEFAULT_CALL_OPTIONS.withExecutor(MoreExecutors.directExecutor()),
            dataPlaneChannel);

    proxyCall.start(new ClientCall.Listener<String>() {}, new Metadata());
    proxyCall.request(1);
    proxyCall.sendMessage("test");
    proxyCall.halfClose();

    assertThat(sidecarLatch.await(5, TimeUnit.SECONDS)).isTrue();
    assertThat(capturedRequests.size()).isAtLeast(1);

    // First request should be ResponseHeaders, and should NOT have attributes
    ProcessingRequest firstReq = capturedRequests.get(0);
    assertThat(firstReq.hasResponseHeaders()).isTrue();
    assertThat(firstReq.getAttributesCount()).isEqualTo(0);

    proxyCall.cancel("Cleanup", null);
    channelManager.close();
  }

  // --- Category 6: Request Header Processing ---

  @Test
  @SuppressWarnings("unchecked")
  public void givenRequestHeaderModeSend_whenStartCalled_thenCallIsBuffered()
      throws Exception {
    String uniqueExtProcServerName = InProcessServerBuilder.generateName();
    String uniqueDataPlaneServerName = InProcessServerBuilder.generateName();
    ExternalProcessor proto = ExternalProcessor.newBuilder()
        .setGrpcService(GrpcService.newBuilder()
            .setGoogleGrpc(GrpcService.GoogleGrpc.newBuilder()
                .setTargetUri("in-process:///" + uniqueExtProcServerName)
                .addChannelCredentialsPlugin(Any.newBuilder()
                    .setTypeUrl("type.googleapis.com/envoy.extensions.grpc_service." 
                + "channel_credentials.insecure.v3.InsecureCredentials")
                    .build())
                .build())
            .build())
        .setProcessingMode(ProcessingMode.newBuilder()
            .setRequestHeaderMode(ProcessingMode.HeaderSendMode.SEND).build())
        .build();
    ConfigOrError<ExternalProcessorFilterConfig> configOrError =
        provider.parseFilterConfig(Any.pack(proto), filterContext);
    assertThat(configOrError.errorDetail).isNull();
    ExternalProcessorFilterConfig filterConfig = configOrError.config;

    final CountDownLatch requestSentLatch = new CountDownLatch(1);
    final AtomicReference<ProcessingRequest> capturedRequest = new AtomicReference<>();
    ExternalProcessorGrpc.ExternalProcessorImplBase extProcImpl;
    extProcImpl = new ExternalProcessorGrpc.ExternalProcessorImplBase() {
      @Override
      @SuppressWarnings("unchecked")
      public StreamObserver<ProcessingRequest> process(
          StreamObserver<ProcessingResponse> responseObserver) {
        ((ServerCallStreamObserver<ProcessingResponse>) responseObserver).request(100);
        return new StreamObserver<ProcessingRequest>() {
          @Override
          public void onNext(ProcessingRequest request) {
            capturedRequest.set(request);
            requestSentLatch.countDown();
          }

          @Override
          public void onError(Throwable t) {
          }

          @Override
          public void onCompleted() {
            responseObserver.onCompleted();
          }
        };
      }
    };
    grpcCleanup.register(InProcessServerBuilder.forName(uniqueExtProcServerName)
        .addService(extProcImpl)
        .directExecutor()
        .build().start());

    CachedChannelManager channelManager = new CachedChannelManager(config -> {
      return grpcCleanup.register(
          InProcessChannelBuilder.forName(uniqueExtProcServerName).directExecutor().build());
    });

    ExternalProcessorClientInterceptor interceptor = new ExternalProcessorClientInterceptor(
        filterConfig, channelManager, scheduler, FAKE_CONTEXT);

    final AtomicBoolean dataPlaneStarted = new AtomicBoolean(false);
    MutableHandlerRegistry uniqueRegistry = new MutableHandlerRegistry();
    grpcCleanup.register(InProcessServerBuilder.forName(uniqueDataPlaneServerName)
        .fallbackHandlerRegistry(uniqueRegistry)
        .directExecutor()
        .build().start());
    uniqueRegistry.addService(ServerServiceDefinition.builder("test.TestService")
        .addMethod(METHOD_SAY_HELLO, ServerCalls.asyncUnaryCall(
            (request, responseObserver) -> {
              dataPlaneStarted.set(true);
              responseObserver.onNext("Hello " + request);
              responseObserver.onCompleted();
            }))
        .build());

    ManagedChannel dataPlaneChannel =
        grpcCleanup.register(
            InProcessChannelBuilder.forName(uniqueDataPlaneServerName).directExecutor().build());

    CallOptions callOptions = DEFAULT_CALL_OPTIONS.withExecutor(MoreExecutors.directExecutor());
    ClientCall<String, String> proxyCall =
        interceptCall(interceptor, METHOD_SAY_HELLO, callOptions, dataPlaneChannel);
    proxyCall.start(new ClientCall.Listener<String>() {}, new Metadata());

    assertThat(requestSentLatch.await(5, TimeUnit.SECONDS)).isTrue();
    assertThat(capturedRequest.get().hasRequestHeaders()).isTrue();

    // Verify main call NOT yet started
    assertThat(dataPlaneStarted.get()).isFalse();
    
    proxyCall.cancel("Cleanup", null);
    channelManager.close();
  }

  @Test
  @SuppressWarnings("unchecked")
  // Note: givenRequestHeaderModeSend_whenExtProcTerminates_thenCallIsActivated tests the case
  // when the ext-proc stream terminates while waiting for call activation.
  public void givenRequestHeaderModeSend_whenExtProcRespondsWithMutations_thenCallIsActivated()
      throws Exception {
    String uniqueExtProcServerName = InProcessServerBuilder.generateName();
    String uniqueDataPlaneServerName = InProcessServerBuilder.generateName();
    ExternalProcessor proto = ExternalProcessor.newBuilder()
        .setGrpcService(GrpcService.newBuilder()
            .setGoogleGrpc(GrpcService.GoogleGrpc.newBuilder()
                .setTargetUri("in-process:///" + uniqueExtProcServerName)
                .addChannelCredentialsPlugin(Any.newBuilder()
                    .setTypeUrl("type.googleapis.com/envoy.extensions.grpc_service." 
                + "channel_credentials.insecure.v3.InsecureCredentials")
                    .build())
                .build())
            .build())
        .setProcessingMode(ProcessingMode.newBuilder()
            .setRequestHeaderMode(ProcessingMode.HeaderSendMode.SEND).build())
        .build();
    ConfigOrError<ExternalProcessorFilterConfig> configOrError =
        provider.parseFilterConfig(Any.pack(proto), filterContext);
    assertThat(configOrError.errorDetail).isNull();
    ExternalProcessorFilterConfig filterConfig = configOrError.config;

    final CountDownLatch appFinishedLatch = new CountDownLatch(1);

    // External Processor Server
    ExternalProcessorGrpc.ExternalProcessorImplBase extProcImpl;
    extProcImpl = new ExternalProcessorGrpc.ExternalProcessorImplBase() {
      @Override
      @SuppressWarnings("unchecked")
      public StreamObserver<ProcessingRequest> process(
          final StreamObserver<ProcessingResponse> responseObserver) {
        ((ServerCallStreamObserver<ProcessingResponse>) responseObserver).request(100);
        return new StreamObserver<ProcessingRequest>() {
          @Override
          public void onNext(ProcessingRequest request) {
            new Thread(() -> {
              if (request.hasRequestHeaders()) {
                try {
                  appFinishedLatch.await();
                } catch (InterruptedException e) {
                  Thread.currentThread().interrupt();
                }
                synchronized (responseObserver) {
                  responseObserver.onNext(ProcessingResponse.newBuilder()
                      .setRequestHeaders(HeadersResponse.newBuilder()
                          .setResponse(CommonResponse.newBuilder()
                              .setHeaderMutation(HeaderMutation.newBuilder()
                                  .addSetHeaders(
                                      io.envoyproxy.envoy.config.core.v3.HeaderValueOption
                                          .newBuilder()
                                          .setHeader(
                                              io.envoyproxy.envoy.config.core.v3.HeaderValue
                                                  .newBuilder()
                                                  .setKey("x-mutated")
                                                  .setValue("true")
                                                  .build())
                                          .build())
                                  .build())
                              .build())
                          .build())
                      .build());
                }
              }
            }).start();
          }

          @Override
          public void onError(Throwable t) {
          }

          @Override
          public void onCompleted() {
            new Thread(() -> {
              synchronized (responseObserver) {
                responseObserver.onCompleted();
              }
            }).start();
          }
        };
      }
    };
    grpcCleanup.register(InProcessServerBuilder.forName(uniqueExtProcServerName)
        .addService(extProcImpl)
        .directExecutor()
        .build().start());

    CachedChannelManager channelManager = new CachedChannelManager(config -> {
      return grpcCleanup.register(
          InProcessChannelBuilder.forName(uniqueExtProcServerName).directExecutor().build());
    });

    ExternalProcessorClientInterceptor interceptor = new ExternalProcessorClientInterceptor(
        filterConfig, channelManager, scheduler, FAKE_CONTEXT);

    final AtomicReference<Metadata> capturedHeaders = new AtomicReference<>();
    final CountDownLatch dataPlaneLatch = new CountDownLatch(1);
    MutableHandlerRegistry uniqueRegistry = new MutableHandlerRegistry();
    grpcCleanup.register(InProcessServerBuilder.forName(uniqueDataPlaneServerName)
        .fallbackHandlerRegistry(uniqueRegistry)
        .directExecutor()
        .build().start());
    uniqueRegistry.addService(ServerInterceptors.intercept(
        ServerServiceDefinition.builder("test.TestService")
            .addMethod(METHOD_SAY_HELLO, ServerCalls.asyncUnaryCall(
                (request, responseObserver) -> {
                  responseObserver.onNext("Hello " + request);
                  responseObserver.onCompleted();
                  dataPlaneLatch.countDown();
                }))
            .build(),
        new ServerInterceptor() {
          @Override
          public <ReqT, RespT> ServerCall.Listener<ReqT> interceptCall(
              ServerCall<ReqT, RespT> call, Metadata headers, ServerCallHandler<ReqT, RespT> next) {
            capturedHeaders.set(headers);
            return next.startCall(call, headers);
          }
        }));

    ManagedChannel dataPlaneChannel = grpcCleanup.register(
        InProcessChannelBuilder.forName(uniqueDataPlaneServerName).directExecutor().build());

    CallOptions callOptions = DEFAULT_CALL_OPTIONS.withExecutor(MoreExecutors.directExecutor());
    ClientCall<String, String> proxyCall =
        interceptCall(interceptor, METHOD_SAY_HELLO, callOptions, dataPlaneChannel);
    
    Metadata headers = new Metadata();
    proxyCall.start(new ClientCall.Listener<String>() {}, headers);

    // Send message and half-close to trigger unary call while the call is buffered
    // (since ext-proc is waiting)
    proxyCall.request(1);
    proxyCall.sendMessage("test");
    proxyCall.halfClose();

    // Release the ext-proc response now that all app events are buffered
    appFinishedLatch.countDown();

    // Verify main call started with mutated headers
    assertThat(dataPlaneLatch.await(5, TimeUnit.SECONDS)).isTrue();
    Metadata finalHeaders = capturedHeaders.get();
    assertThat(
            finalHeaders.get(Metadata.Key.of("x-mutated", Metadata.ASCII_STRING_MARSHALLER)))
        .isEqualTo("true");
    
    proxyCall.cancel("Cleanup", null);
    channelManager.close();
  }

  @Test
  @SuppressWarnings("unchecked")
  public void givenHeaderModeSend_whenCallHasBinaryHeaders_thenBinaryHeadersForwarded()
      throws Exception {
    String uniqueExtProcServerName = InProcessServerBuilder.generateName();
    String uniqueDataPlaneServerName = InProcessServerBuilder.generateName();
    ExternalProcessor proto = ExternalProcessor.newBuilder()
        .setGrpcService(GrpcService.newBuilder()
            .setGoogleGrpc(GrpcService.GoogleGrpc.newBuilder()
                .setTargetUri("in-process:///" + uniqueExtProcServerName)
                .addChannelCredentialsPlugin(Any.newBuilder()
                    .setTypeUrl("type.googleapis.com/envoy.extensions.grpc_service." 
                + "channel_credentials.insecure.v3.InsecureCredentials")
                    .build())
                .build())
            .build())
        .setProcessingMode(ProcessingMode.newBuilder()
            .setRequestHeaderMode(ProcessingMode.HeaderSendMode.SEND).build())
        .build();
    ConfigOrError<ExternalProcessorFilterConfig> configOrError =
        provider.parseFilterConfig(Any.pack(proto), filterContext);
    assertThat(configOrError.errorDetail).isNull();
    ExternalProcessorFilterConfig filterConfig = configOrError.config;

    final AtomicReference<ProcessingRequest> capturedRequest = new AtomicReference<>();
    final CountDownLatch extProcLatch = new CountDownLatch(1);

    // External Processor Server
    ExternalProcessorGrpc.ExternalProcessorImplBase extProcImpl =
        new ExternalProcessorGrpc.ExternalProcessorImplBase() {
          @Override
          @SuppressWarnings("unchecked")
          public StreamObserver<ProcessingRequest> process(
              final StreamObserver<ProcessingResponse> responseObserver) {
            ((ServerCallStreamObserver<ProcessingResponse>) responseObserver).request(100);
            return new StreamObserver<ProcessingRequest>() {
              @Override
              public void onNext(ProcessingRequest request) {
                if (request.hasRequestHeaders()) {
                  capturedRequest.set(request);
                }
                new Thread(() -> {
                  synchronized (responseObserver) {
                    if (request.hasRequestHeaders()) {
                      responseObserver.onNext(ProcessingResponse.newBuilder()
                          .setRequestHeaders(HeadersResponse.newBuilder().build())
                          .build());
                    }
                  }
                  extProcLatch.countDown();
                }).start();
              }

              @Override
              public void onError(Throwable t) {
              }

              @Override
              public void onCompleted() {
                synchronized (responseObserver) {
                  responseObserver.onCompleted();
                }
              }
            };
          }
        };
    grpcCleanup.register(InProcessServerBuilder.forName(uniqueExtProcServerName)
        .addService(extProcImpl)
        .directExecutor()
        .build().start());

    CachedChannelManager channelManager = new CachedChannelManager(config -> {
      return grpcCleanup.register(
          InProcessChannelBuilder.forName(uniqueExtProcServerName).directExecutor().build());
    });

    ExternalProcessorClientInterceptor interceptor = new ExternalProcessorClientInterceptor(
        filterConfig, channelManager, scheduler, FAKE_CONTEXT);

    MutableHandlerRegistry uniqueRegistry = new MutableHandlerRegistry();
    grpcCleanup.register(InProcessServerBuilder.forName(uniqueDataPlaneServerName)
        .fallbackHandlerRegistry(uniqueRegistry)
        .directExecutor()
        .build().start());
    uniqueRegistry.addService(ServerServiceDefinition.builder("test.TestService")
        .addMethod(METHOD_SAY_HELLO, ServerCalls.asyncUnaryCall(
            (request, responseObserver) -> {
              responseObserver.onNext("Hello " + request);
              responseObserver.onCompleted();
            }))
        .build());

    ManagedChannel dataPlaneChannel = grpcCleanup.register(
        InProcessChannelBuilder.forName(uniqueDataPlaneServerName).directExecutor().build());

    CallOptions callOptions = DEFAULT_CALL_OPTIONS.withExecutor(MoreExecutors.directExecutor());
    ClientCall<String, String> proxyCall =
        interceptCall(interceptor, METHOD_SAY_HELLO, callOptions, dataPlaneChannel);
    
    Metadata headers = new Metadata();
    headers.put(
        Metadata.Key.of("x-bin-key-bin", Metadata.BINARY_BYTE_MARSHALLER),
        new byte[] {4, 5, 6});
    proxyCall.start(new ClientCall.Listener<String>() {}, headers);

    proxyCall.request(1);
    proxyCall.sendMessage("test");
    proxyCall.halfClose();

    assertThat(extProcLatch.await(5, TimeUnit.SECONDS)).isTrue();
    ProcessingRequest req = capturedRequest.get();
    assertThat(req).isNotNull();
    assertThat(req.hasRequestHeaders()).isTrue();
    
    // Find x-bin-key-bin header in HeaderMap
    io.envoyproxy.envoy.config.core.v3.HeaderValue foundHeader = null;
    for (io.envoyproxy.envoy.config.core.v3.HeaderValue hv
        : req.getRequestHeaders().getHeaders().getHeadersList()) {
      if (hv.getKey().equals("x-bin-key-bin")) {
        foundHeader = hv;
        break;
      }
    }
    assertThat(foundHeader).isNotNull();
    assertThat(foundHeader.getRawValue()).isEqualTo(ByteString.copyFromUtf8("BAUG"));

    proxyCall.cancel("Cleanup", null);
    channelManager.close();
  }

  @Test
  @SuppressWarnings("unchecked")
  public void givenRequestHeaderModeSkip_whenStartCalled_thenCallIsActivated() throws Exception {
    String uniqueExtProcServerName = InProcessServerBuilder.generateName();
    String uniqueDataPlaneServerName = InProcessServerBuilder.generateName();
    ExternalProcessor proto = ExternalProcessor.newBuilder()
        .setGrpcService(GrpcService.newBuilder()
            .setGoogleGrpc(GrpcService.GoogleGrpc.newBuilder()
                .setTargetUri("in-process:///" + uniqueExtProcServerName)
                .addChannelCredentialsPlugin(Any.newBuilder()
                    .setTypeUrl("type.googleapis.com/envoy.extensions.grpc_service." 
                + "channel_credentials.insecure.v3.InsecureCredentials")
                    .build())
                .build())
            .build())
        .setProcessingMode(ProcessingMode.newBuilder()
            .setRequestHeaderMode(ProcessingMode.HeaderSendMode.SKIP).build())
        .build();
    ConfigOrError<ExternalProcessorFilterConfig> configOrError =
        provider.parseFilterConfig(Any.pack(proto), filterContext);
    assertThat(configOrError.errorDetail).isNull();
    ExternalProcessorFilterConfig filterConfig = configOrError.config;

    // External Processor Server
    final AtomicInteger sidecarMessages = new AtomicInteger(0);
    ExternalProcessorGrpc.ExternalProcessorImplBase extProcImpl;
    extProcImpl = new ExternalProcessorGrpc.ExternalProcessorImplBase() {
      @Override
      @SuppressWarnings("unchecked")
      public StreamObserver<ProcessingRequest> process(
          StreamObserver<ProcessingResponse> responseObserver) {
        ((ServerCallStreamObserver<ProcessingResponse>) responseObserver).request(100);
        return new StreamObserver<ProcessingRequest>() {
          @Override
          public void onNext(ProcessingRequest request) {
            sidecarMessages.incrementAndGet();
          }

          @Override
          public void onError(Throwable t) {
          }

          @Override
          public void onCompleted() {
            responseObserver.onCompleted();
          }
        };
      }
    };
    grpcCleanup.register(InProcessServerBuilder.forName(uniqueExtProcServerName)
        .addService(extProcImpl)
        .directExecutor()
        .build().start());

    CachedChannelManager channelManager = new CachedChannelManager(config -> {
      return grpcCleanup.register(
          InProcessChannelBuilder.forName(uniqueExtProcServerName).directExecutor().build());
    });

    ExternalProcessorClientInterceptor interceptor = new ExternalProcessorClientInterceptor(
        filterConfig, channelManager, scheduler, FAKE_CONTEXT);

    final CountDownLatch dataPlaneLatch = new CountDownLatch(1);
    MutableHandlerRegistry uniqueRegistry = new MutableHandlerRegistry();
    grpcCleanup.register(InProcessServerBuilder.forName(uniqueDataPlaneServerName)
        .fallbackHandlerRegistry(uniqueRegistry)
        .directExecutor()
        .build().start());
    uniqueRegistry.addService(ServerServiceDefinition.builder("test.TestService")
        .addMethod(METHOD_SAY_HELLO, ServerCalls.asyncUnaryCall(
            (request, responseObserver) -> {
              responseObserver.onNext("Hello " + request);
              responseObserver.onCompleted();
              dataPlaneLatch.countDown();
            }))
        .build());

    ManagedChannel dataPlaneChannel = grpcCleanup.register(
        InProcessChannelBuilder.forName(uniqueDataPlaneServerName).directExecutor().build());

    CallOptions callOptions = DEFAULT_CALL_OPTIONS.withExecutor(MoreExecutors.directExecutor());
    ClientCall<String, String> proxyCall =
        interceptCall(interceptor, METHOD_SAY_HELLO, callOptions, dataPlaneChannel);
    
    Metadata headers = new Metadata();
    proxyCall.start(new ClientCall.Listener<String>() {}, headers);

    // Send message and half-close to trigger unary call
    proxyCall.request(1);
    proxyCall.sendMessage("test");
    proxyCall.halfClose();

    // Verify main call started immediately
    assertThat(dataPlaneLatch.await(5, TimeUnit.SECONDS)).isTrue();
    
    // Verify sidecar RECEIVED message about headers because default is SEND
    assertThat(sidecarMessages.get()).isEqualTo(1);
    
    proxyCall.cancel("Cleanup", null);
    channelManager.close();
  }

  @Test
  @SuppressWarnings("unchecked")
  public void
      givenRequestHeaderModeSkip_whenBodyProcessingEnabled_thenFirstRequestToExtProcIsRequestBody()
          throws Exception {
    String uniqueExtProcServerName = InProcessServerBuilder.generateName();
    String uniqueDataPlaneServerName = InProcessServerBuilder.generateName();
    ExternalProcessor proto = ExternalProcessor.newBuilder()
        .setGrpcService(GrpcService.newBuilder()
            .setGoogleGrpc(GrpcService.GoogleGrpc.newBuilder()
                .setTargetUri("in-process:///" + uniqueExtProcServerName)
                .addChannelCredentialsPlugin(Any.newBuilder()
                    .setTypeUrl("type.googleapis.com/envoy.extensions.grpc_service." 
                + "channel_credentials.insecure.v3.InsecureCredentials")
                    .build())
                .build())
            .build())
        .setProcessingMode(ProcessingMode.newBuilder()
            .setRequestHeaderMode(ProcessingMode.HeaderSendMode.SKIP)
            .setRequestBodyMode(ProcessingMode.BodySendMode.GRPC)
            .build())
        .build();
    ConfigOrError<ExternalProcessorFilterConfig> configOrError =
        provider.parseFilterConfig(Any.pack(proto), filterContext);
    assertThat(configOrError.errorDetail).isNull();
    ExternalProcessorFilterConfig filterConfig = configOrError.config;

    final CountDownLatch extProcLatch = new CountDownLatch(1);
    final List<ProcessingRequest> capturedRequests =
        Collections.synchronizedList(new ArrayList<>());
    ExternalProcessorGrpc.ExternalProcessorImplBase extProcImpl =
        new ExternalProcessorGrpc.ExternalProcessorImplBase() {
          @Override
          @SuppressWarnings("unchecked")
          public StreamObserver<ProcessingRequest> process(
              final StreamObserver<ProcessingResponse> responseObserver) {
            ((ServerCallStreamObserver<ProcessingResponse>) responseObserver).request(100);
            return new StreamObserver<ProcessingRequest>() {
              @Override
              public void onNext(ProcessingRequest request) {
                capturedRequests.add(request);
                if (request.hasRequestBody()) {
                  responseObserver.onNext(ProcessingResponse.newBuilder()
                      .setRequestBody(BodyResponse.newBuilder().build())
                      .build());
                  extProcLatch.countDown();
                }
              }

              @Override
              public void onError(Throwable t) {}

              @Override
              public void onCompleted() {
                responseObserver.onCompleted();
              }
            };
          }
        };
    grpcCleanup.register(InProcessServerBuilder.forName(uniqueExtProcServerName)
        .addService(extProcImpl)
        .directExecutor()
        .build().start());

    CachedChannelManager channelManager = new CachedChannelManager(config -> {
      return grpcCleanup.register(
          InProcessChannelBuilder.forName(uniqueExtProcServerName).directExecutor().build());
    });

    ExternalProcessorClientInterceptor interceptor = new ExternalProcessorClientInterceptor(
        filterConfig, channelManager, scheduler, FAKE_CONTEXT);

    MutableHandlerRegistry uniqueRegistry = new MutableHandlerRegistry();
    grpcCleanup.register(InProcessServerBuilder.forName(uniqueDataPlaneServerName)
        .fallbackHandlerRegistry(uniqueRegistry)
        .directExecutor()
        .build().start());
    uniqueRegistry.addService(ServerServiceDefinition.builder("test.TestService")
        .addMethod(METHOD_SAY_HELLO, ServerCalls.asyncUnaryCall(
            (request, responseObserver) -> {
              responseObserver.onNext("Hello " + request);
              responseObserver.onCompleted();
            }))
        .build());

    ManagedChannel dataPlaneChannel = grpcCleanup.register(
        InProcessChannelBuilder.forName(uniqueDataPlaneServerName).directExecutor().build());

    CallOptions callOptions = DEFAULT_CALL_OPTIONS.withExecutor(MoreExecutors.directExecutor());
    ClientCall<String, String> proxyCall =
        interceptCall(interceptor, METHOD_SAY_HELLO, callOptions, dataPlaneChannel);
    
    proxyCall.start(new ClientCall.Listener<String>() {}, new Metadata());
    proxyCall.request(1);
    proxyCall.sendMessage("test-message");
    proxyCall.halfClose();

    assertThat(extProcLatch.await(5, TimeUnit.SECONDS)).isTrue();
    
    // The requests sent during the request flow should be body requests,
    // and no request header message should be sent.
    assertThat(capturedRequests).hasSize(2);
    assertThat(capturedRequests.get(0).hasRequestHeaders()).isFalse();
    assertThat(capturedRequests.get(0).hasRequestBody()).isTrue();
    assertThat(capturedRequests.get(0).getRequestBody().getBody().toStringUtf8())
        .isEqualTo("test-message");
    assertThat(capturedRequests.get(1).hasRequestHeaders()).isFalse();
    assertThat(capturedRequests.get(1).hasRequestBody()).isTrue();
    assertThat(capturedRequests.get(1).getRequestBody().getEndOfStreamWithoutMessage()).isTrue();

    proxyCall.cancel("Cleanup", null);
    channelManager.close();
  }

  // --- Category 7: Body Mutation: Outbound/Request (GRPC Mode) ---

  @Test
  @SuppressWarnings("unchecked")
  public void givenRequestBodyModeGrpc_whenSendMessageCalled_thenMessageSentToExtProc()
      throws Exception {
    String uniqueExtProcServerName = "extProc-sendMessage-" + InProcessServerBuilder.generateName();
    String uniqueDataPlaneServerName =
        "dataPlane-sendMessage-" + InProcessServerBuilder.generateName();
    ExternalProcessor proto = ExternalProcessor.newBuilder()
        .setGrpcService(GrpcService.newBuilder()
            .setGoogleGrpc(GrpcService.GoogleGrpc.newBuilder()
                .setTargetUri("in-process:///" + uniqueExtProcServerName)
                .addChannelCredentialsPlugin(Any.newBuilder()
                    .setTypeUrl("type.googleapis.com/envoy.extensions.grpc_service." 
                + "channel_credentials.insecure.v3.InsecureCredentials")
                    .build())
                .build())
            .build())
        .setProcessingMode(ProcessingMode.newBuilder()
            .setRequestHeaderMode(ProcessingMode.HeaderSendMode.SKIP)
            .setRequestBodyMode(ProcessingMode.BodySendMode.GRPC).build())
        .build();
    ConfigOrError<ExternalProcessorFilterConfig> configOrError =
        provider.parseFilterConfig(Any.pack(proto), filterContext);
    assertThat(configOrError.errorDetail).isNull();
    ExternalProcessorFilterConfig filterConfig = configOrError.config;

    final CountDownLatch bodySentLatch = new CountDownLatch(1);
    final AtomicReference<ProcessingRequest> capturedRequest = new AtomicReference<>();
    ExternalProcessorGrpc.ExternalProcessorImplBase extProcImpl;
    extProcImpl = new ExternalProcessorGrpc.ExternalProcessorImplBase() {
      @Override
      @SuppressWarnings("unchecked")
      public StreamObserver<ProcessingRequest> process(
          final StreamObserver<ProcessingResponse> responseObserver) {
        ((ServerCallStreamObserver<ProcessingResponse>) responseObserver).request(100);
        return new StreamObserver<ProcessingRequest>() {
          @Override
          public void onNext(ProcessingRequest request) {
            new Thread(() -> {
              synchronized (responseObserver) {
                if (request.hasRequestHeaders()) {
                  responseObserver.onNext(ProcessingResponse.newBuilder()
                      .setRequestHeaders(HeadersResponse.newBuilder().build())
                      .build());
                } else if (request.hasRequestBody()) {
                  if (capturedRequest.get() == null
                      && !request.getRequestBody().getBody().isEmpty()) {
                    capturedRequest.set(request);
                    bodySentLatch.countDown();
                  }
                  BodyResponse.Builder bodyResponse = BodyResponse.newBuilder();
                  if (request.getRequestBody().getBody().isEmpty()
                      && request.getRequestBody().getEndOfStreamWithoutMessage()) {
                    bodyResponse.setResponse(CommonResponse.newBuilder()
                        .setBodyMutation(BodyMutation.newBuilder()
                            .setStreamedResponse(StreamedBodyResponse.newBuilder()
                                .setEndOfStream(true)
                                .build())
                            .build())
                        .build());
                  } else {
                    bodyResponse.setResponse(CommonResponse.newBuilder()
                        .setBodyMutation(BodyMutation.newBuilder()
                            .setStreamedResponse(StreamedBodyResponse.newBuilder()
                                .setEndOfStream(request.getRequestBody().getEndOfStream())
                                .build())
                            .build())
                        .build());
                  }
                  responseObserver.onNext(ProcessingResponse.newBuilder()
                      .setRequestBody(bodyResponse.build())
                      .build());
                }
              }
            }).start();
          }

          @Override
          public void onError(Throwable t) {
          }

          @Override
          public void onCompleted() {
            new Thread(() -> {
              synchronized (responseObserver) {
                responseObserver.onCompleted();
              }
            }).start();
          }
        };
      }
    };
    grpcCleanup.register(InProcessServerBuilder.forName(uniqueExtProcServerName)
        .addService(extProcImpl)
        .directExecutor()
        .build().start());

    CachedChannelManager channelManager = new CachedChannelManager(config -> {
      return grpcCleanup.register(
          InProcessChannelBuilder.forName(uniqueExtProcServerName).directExecutor().build());
    });

    ExternalProcessorClientInterceptor interceptor = new ExternalProcessorClientInterceptor(
        filterConfig, channelManager, scheduler, FAKE_CONTEXT);

    MutableHandlerRegistry uniqueRegistry = new MutableHandlerRegistry();
    grpcCleanup.register(InProcessServerBuilder.forName(uniqueDataPlaneServerName)
        .fallbackHandlerRegistry(uniqueRegistry)
        .directExecutor()
        .build().start());

    uniqueRegistry.addService(ServerServiceDefinition.builder("test.TestService")
        .addMethod(METHOD_SAY_HELLO, ServerCalls.asyncUnaryCall(
            (request, responseObserver) -> {
              responseObserver.onNext("Hello " + request);
              responseObserver.onCompleted();
            }))
        .build());

    ManagedChannel dataPlaneChannel = grpcCleanup.register(
        InProcessChannelBuilder.forName(uniqueDataPlaneServerName).directExecutor().build());

    CallOptions callOptions = DEFAULT_CALL_OPTIONS.withExecutor(MoreExecutors.directExecutor());
    ClientCall<String, String> proxyCall =
        interceptCall(interceptor, METHOD_SAY_HELLO, callOptions, dataPlaneChannel);

    proxyCall.start(new ClientCall.Listener<String>() {}, new Metadata());
    proxyCall.request(1);
    proxyCall.sendMessage("Hello World");
    proxyCall.halfClose();

    assertThat(bodySentLatch.await(5, TimeUnit.SECONDS)).isTrue();
    assertThat(capturedRequest.get().getRequestBody().getBody().toStringUtf8())
        .contains("Hello World");

    proxyCall.cancel("Cleanup", null);
    channelManager.close();
  }

  @Test
  @SuppressWarnings("unchecked")
  public void givenRequestBodyModeGrpc_whenExtProcRespondsWithMutatedBody_thenMutatedBodyForwarded()
      throws Exception {
    String uniqueExtProcServerName =
        "extProc-mutatedBody-" + InProcessServerBuilder.generateName();
    String uniqueDataPlaneServerName =
        "dataPlane-mutatedBody-" + InProcessServerBuilder.generateName();
    ExternalProcessor proto = ExternalProcessor.newBuilder()
        .setGrpcService(GrpcService.newBuilder()
            .setGoogleGrpc(GrpcService.GoogleGrpc.newBuilder()
                .setTargetUri("in-process:///" + uniqueExtProcServerName)
                .addChannelCredentialsPlugin(Any.newBuilder()
                    .setTypeUrl("type.googleapis.com/envoy.extensions.grpc_service." 
                + "channel_credentials.insecure.v3.InsecureCredentials")
                    .build())
                .build())
            .build())
        .setProcessingMode(ProcessingMode.newBuilder()
            .setRequestHeaderMode(ProcessingMode.HeaderSendMode.SKIP)
            .setRequestBodyMode(ProcessingMode.BodySendMode.GRPC).build())
        .build();
    ConfigOrError<ExternalProcessorFilterConfig> configOrError =
        provider.parseFilterConfig(Any.pack(proto), filterContext);
    assertThat(configOrError.errorDetail).isNull();
    ExternalProcessorFilterConfig filterConfig = configOrError.config;

    // External Processor Server
    ExternalProcessorGrpc.ExternalProcessorImplBase extProcImpl;
    extProcImpl = new ExternalProcessorGrpc.ExternalProcessorImplBase() {
      @Override
      @SuppressWarnings("unchecked")
      public StreamObserver<ProcessingRequest> process(
          final StreamObserver<ProcessingResponse> responseObserver) {
        ((ServerCallStreamObserver<ProcessingResponse>) responseObserver).request(100);
        return new StreamObserver<ProcessingRequest>() {
          @Override
          public void onNext(ProcessingRequest request) {
            if (request.hasRequestHeaders()) {
              responseObserver.onNext(ProcessingResponse.newBuilder()
                  .setRequestHeaders(HeadersResponse.newBuilder().build())
                  .build());
              return;
            }
            if (request.hasRequestBody()) {
              BodyResponse.Builder bodyResponse = BodyResponse.newBuilder();
              if (request.getRequestBody().getBody().isEmpty()
                  && request.getRequestBody().getEndOfStreamWithoutMessage()) {
                bodyResponse.setResponse(CommonResponse.newBuilder()
                    .setBodyMutation(BodyMutation.newBuilder()
                        .setStreamedResponse(StreamedBodyResponse.newBuilder()
                            .setEndOfStream(true)
                            .setEndOfStreamWithoutMessage(true)
                            .build())
                        .build())
                    .build());
              } else {
                bodyResponse.setResponse(CommonResponse.newBuilder()
                    .setBodyMutation(BodyMutation.newBuilder()
                        .setStreamedResponse(StreamedBodyResponse.newBuilder()
                            .setBody(ByteString.copyFromUtf8("Mutated"))
                            .setEndOfStream(request.getRequestBody().getEndOfStream())
                            .build())
                        .build())
                    .build());
              }
              responseObserver.onNext(ProcessingResponse.newBuilder()
                  .setRequestBody(bodyResponse.build())
                  .build());
            }
          }

          @Override
          public void onError(Throwable t) {
          }

          @Override
          public void onCompleted() {
            responseObserver.onCompleted();
          }
        };
      }
    };
    grpcCleanup.register(InProcessServerBuilder.forName(uniqueExtProcServerName)
        .addService(extProcImpl)
        .directExecutor()
        .build().start());

    CachedChannelManager channelManager = new CachedChannelManager(config -> {
      return grpcCleanup.register(
          InProcessChannelBuilder.forName(uniqueExtProcServerName).directExecutor().build());
    });

    ExternalProcessorClientInterceptor interceptor = new ExternalProcessorClientInterceptor(
        filterConfig, channelManager, scheduler, FAKE_CONTEXT);

    final AtomicReference<String> receivedBody = new AtomicReference<>();
    final CountDownLatch dataPlaneLatch = new CountDownLatch(1);
    MutableHandlerRegistry uniqueRegistry = new MutableHandlerRegistry();
    grpcCleanup.register(InProcessServerBuilder.forName(uniqueDataPlaneServerName)
        .fallbackHandlerRegistry(uniqueRegistry)
        .directExecutor()
        .build().start());

    uniqueRegistry.addService(ServerServiceDefinition.builder("test.TestService")
        .addMethod(METHOD_SAY_HELLO, ServerCalls.asyncUnaryCall(
            (request, responseObserver) -> {
              receivedBody.set(request);
              responseObserver.onNext("Hello");
              responseObserver.onCompleted();
              dataPlaneLatch.countDown();
            }))
        .build());

    ManagedChannel dataPlaneChannel = grpcCleanup.register(
        InProcessChannelBuilder.forName(uniqueDataPlaneServerName).directExecutor().build());

    CallOptions callOptions = DEFAULT_CALL_OPTIONS.withExecutor(MoreExecutors.directExecutor());
    ClientCall<String, String> proxyCall =
        interceptCall(interceptor, METHOD_SAY_HELLO, callOptions, dataPlaneChannel);
    proxyCall.start(new ClientCall.Listener<String>() {}, new Metadata());

    proxyCall.request(1);
    proxyCall.sendMessage("Original");
    proxyCall.halfClose();

    assertThat(dataPlaneLatch.await(5, TimeUnit.SECONDS)).isTrue();
    assertThat(receivedBody.get()).isEqualTo("Mutated");

    proxyCall.cancel("Cleanup", null);
    channelManager.close();
  }

  @Test
  @SuppressWarnings("unchecked")
  public void givenRequestBodyModeGrpc_whenExtProcRespondsEmpty_thenEmptyMsgDelivered()
      throws Exception {
    String uniqueExtProcServerName =
        "extProc-emptyMsg-" + InProcessServerBuilder.generateName();
    String uniqueDataPlaneServerName =
        "dataPlane-emptyMsg-" + InProcessServerBuilder.generateName();
    ExternalProcessor proto = ExternalProcessor.newBuilder()
        .setGrpcService(GrpcService.newBuilder()
            .setGoogleGrpc(GrpcService.GoogleGrpc.newBuilder()
                .setTargetUri("in-process:///" + uniqueExtProcServerName)
                .addChannelCredentialsPlugin(Any.newBuilder()
                    .setTypeUrl("type.googleapis.com/envoy.extensions.grpc_service." 
                + "channel_credentials.insecure.v3.InsecureCredentials")
                    .build())
                .build())
            .build())
        .setProcessingMode(ProcessingMode.newBuilder()
            .setRequestHeaderMode(ProcessingMode.HeaderSendMode.SKIP)
            .setResponseHeaderMode(ProcessingMode.HeaderSendMode.SKIP)
            .setResponseTrailerMode(ProcessingMode.HeaderSendMode.SKIP)
            .setRequestBodyMode(ProcessingMode.BodySendMode.GRPC).build())
        .build();
    ConfigOrError<ExternalProcessorFilterConfig> configOrError =
        provider.parseFilterConfig(Any.pack(proto), filterContext);
    assertThat(configOrError.errorDetail).isNull();
    ExternalProcessorFilterConfig filterConfig = configOrError.config;

    // External Processor Server
    ExternalProcessorGrpc.ExternalProcessorImplBase extProcImpl;
    extProcImpl = new ExternalProcessorGrpc.ExternalProcessorImplBase() {
      @Override
      @SuppressWarnings("unchecked")
      public StreamObserver<ProcessingRequest> process(
          final StreamObserver<ProcessingResponse> responseObserver) {
        ((ServerCallStreamObserver<ProcessingResponse>) responseObserver).request(100);
        return new StreamObserver<ProcessingRequest>() {
          @Override
          public void onNext(ProcessingRequest request) {
            if (request.hasRequestBody()) {
              BodyResponse.Builder bodyResponse = BodyResponse.newBuilder();
              if (request.getRequestBody().getBody().isEmpty()
                  && request.getRequestBody().getEndOfStreamWithoutMessage()) {
                bodyResponse.setResponse(CommonResponse.newBuilder()
                    .setBodyMutation(BodyMutation.newBuilder()
                        .setStreamedResponse(StreamedBodyResponse.newBuilder()
                            .setEndOfStream(true)
                            .setEndOfStreamWithoutMessage(true)
                            .build())
                        .build())
                    .build());
              } else {
                bodyResponse.setResponse(CommonResponse.newBuilder()
                    .setBodyMutation(BodyMutation.newBuilder()
                        .setStreamedResponse(StreamedBodyResponse.newBuilder()
                            .setBody(ByteString.EMPTY)
                            .setEndOfStream(request.getRequestBody().getEndOfStream())
                            .build())
                        .build())
                    .build());
              }
              responseObserver.onNext(ProcessingResponse.newBuilder()
                  .setRequestBody(bodyResponse.build())
                  .build());
            }
          }

          @Override
          public void onError(Throwable t) {
          }

          @Override
          public void onCompleted() {
            responseObserver.onCompleted();
          }
        };
      }
    };
    grpcCleanup.register(InProcessServerBuilder.forName(uniqueExtProcServerName)
        .addService(extProcImpl)
        .directExecutor()
        .build().start());

    CachedChannelManager channelManager = new CachedChannelManager(config -> {
      return grpcCleanup.register(
          InProcessChannelBuilder.forName(uniqueExtProcServerName).directExecutor().build());
    });

    ExternalProcessorClientInterceptor interceptor = new ExternalProcessorClientInterceptor(
        filterConfig, channelManager, scheduler, FAKE_CONTEXT);

    final AtomicReference<String> receivedBody = new AtomicReference<>();
    final CountDownLatch dataPlaneLatch = new CountDownLatch(1);
    MutableHandlerRegistry uniqueRegistry = new MutableHandlerRegistry();
    grpcCleanup.register(InProcessServerBuilder.forName(uniqueDataPlaneServerName)
        .fallbackHandlerRegistry(uniqueRegistry)
        .directExecutor()
        .build().start());

    uniqueRegistry.addService(ServerServiceDefinition.builder("test.TestService")
        .addMethod(METHOD_SAY_HELLO, ServerCalls.asyncUnaryCall(
            (request, responseObserver) -> {
              receivedBody.set(request);
              responseObserver.onNext("Hello");
              responseObserver.onCompleted();
              dataPlaneLatch.countDown();
            }))
        .build());

    ManagedChannel dataPlaneChannel = grpcCleanup.register(
        InProcessChannelBuilder.forName(uniqueDataPlaneServerName).directExecutor().build());

    CallOptions callOptions = DEFAULT_CALL_OPTIONS.withExecutor(MoreExecutors.directExecutor());
    ClientCall<String, String> proxyCall =
        interceptCall(interceptor, METHOD_SAY_HELLO, callOptions, dataPlaneChannel);
    final AtomicReference<Status> clientStatus = new AtomicReference<>();
    final CountDownLatch clientCloseLatch = new CountDownLatch(1);
    proxyCall.start(new ClientCall.Listener<String>() {
      @Override
      public void onClose(Status status, Metadata trailers) {
        clientStatus.set(status);
        clientCloseLatch.countDown();
      }
    }, new Metadata());

    proxyCall.request(1);
    proxyCall.sendMessage("Original");
    proxyCall.halfClose();

    boolean dataPlaneOk = dataPlaneLatch.await(5, TimeUnit.SECONDS);
    boolean clientClosedOk = clientCloseLatch.await(5, TimeUnit.SECONDS);

    assertThat(dataPlaneOk).isTrue();
    assertThat(receivedBody.get()).isEqualTo("");
    assertThat(clientClosedOk).isTrue();
    assertThat(clientStatus.get().isOk()).isTrue();

    proxyCall.cancel("Cleanup", null);
    channelManager.close();
  }

  @Test
  @SuppressWarnings("unchecked")
  public void givenExtProcSignaledEndOfStream_whenClientSendsMoreMessages_thenMessagesDiscarded()
      throws Exception {
    String uniqueExtProcServerName =
        "extProc-discarded-" + InProcessServerBuilder.generateName();
    String uniqueDataPlaneServerName =
        "dataPlane-discarded-" + InProcessServerBuilder.generateName();
    ExternalProcessor proto = ExternalProcessor.newBuilder()
        .setGrpcService(GrpcService.newBuilder()
            .setGoogleGrpc(GrpcService.GoogleGrpc.newBuilder()
                .setTargetUri("in-process:///" + uniqueExtProcServerName)
                .addChannelCredentialsPlugin(Any.newBuilder()
                    .setTypeUrl("type.googleapis.com/envoy.extensions.grpc_service." 
                + "channel_credentials.insecure.v3.InsecureCredentials")
                    .build())
                .build())
            .build())
        .setProcessingMode(ProcessingMode.newBuilder()
            .setRequestHeaderMode(ProcessingMode.HeaderSendMode.SKIP)
            .setRequestBodyMode(ProcessingMode.BodySendMode.GRPC).build())
        .build();
    ConfigOrError<ExternalProcessorFilterConfig> configOrError =
        provider.parseFilterConfig(Any.pack(proto), filterContext);
    assertThat(configOrError.errorDetail).isNull();
    ExternalProcessorFilterConfig filterConfig = configOrError.config;

    // External Processor Server
    final AtomicInteger sidecarMessages = new AtomicInteger(0);
    ExternalProcessorGrpc.ExternalProcessorImplBase extProcImpl;
    extProcImpl = new ExternalProcessorGrpc.ExternalProcessorImplBase() {
      @Override
      @SuppressWarnings("unchecked")
      public StreamObserver<ProcessingRequest> process(
          final StreamObserver<ProcessingResponse> responseObserver) {
        ((ServerCallStreamObserver<ProcessingResponse>) responseObserver).request(100);
        return new StreamObserver<ProcessingRequest>() {
          @Override
          public void onNext(ProcessingRequest request) {
            if (request.hasRequestHeaders()) {
              responseObserver.onNext(ProcessingResponse.newBuilder()
                  .setRequestHeaders(HeadersResponse.newBuilder().build())
                  .build());
            } else if (request.hasRequestBody()) {
              sidecarMessages.incrementAndGet();
              boolean triggerEos =
                  request.getRequestBody().getBody().toStringUtf8().equals("Trigger EOS");
              BodyResponse.Builder bodyResponse = BodyResponse.newBuilder();
              if (triggerEos || (request.getRequestBody().getBody().isEmpty()
                  && request.getRequestBody().getEndOfStreamWithoutMessage())) {
                bodyResponse.setResponse(CommonResponse.newBuilder()
                    .setBodyMutation(BodyMutation.newBuilder()
                        .setStreamedResponse(StreamedBodyResponse.newBuilder()
                            .setBody(request.getRequestBody().getBody()) // SEND ORIGINAL BODY!
                            .setEndOfStream(true)
                            .build())
                        .build())
                    .build());
              } else {
                bodyResponse.setResponse(CommonResponse.newBuilder()
                    .setBodyMutation(BodyMutation.newBuilder()
                        .setStreamedResponse(StreamedBodyResponse.newBuilder()
                            .setEndOfStream(request.getRequestBody().getEndOfStream())
                            .build())
                        .build())
                    .build());
              }
              responseObserver.onNext(ProcessingResponse.newBuilder()
                  .setRequestBody(bodyResponse.build())
                  .build());
            }
          }

          @Override
          public void onError(Throwable t) {
          }

          @Override
          public void onCompleted() {
            responseObserver.onCompleted();
          }
        };
      }
    };
    grpcCleanup.register(InProcessServerBuilder.forName(uniqueExtProcServerName)
        .addService(extProcImpl)
        .directExecutor()
        .build().start());

    CachedChannelManager channelManager = new CachedChannelManager(config -> {
      return grpcCleanup.register(
          InProcessChannelBuilder.forName(uniqueExtProcServerName).directExecutor().build());
    });

    ExternalProcessorClientInterceptor interceptor = new ExternalProcessorClientInterceptor(
        filterConfig, channelManager, scheduler, FAKE_CONTEXT);

    final AtomicInteger dataPlaneMessages = new AtomicInteger(0);
    final CountDownLatch dataPlaneHalfCloseLatch = new CountDownLatch(1);
    MutableHandlerRegistry uniqueRegistry = new MutableHandlerRegistry();
    grpcCleanup.register(InProcessServerBuilder.forName(uniqueDataPlaneServerName)
        .fallbackHandlerRegistry(uniqueRegistry)
        .directExecutor()
        .build().start());

    uniqueRegistry.addService(ServerServiceDefinition.builder("test.TestService")
        .addMethod(METHOD_SAY_HELLO, ServerCalls.asyncUnaryCall(
            (request, responseObserver) -> {
              dataPlaneMessages.incrementAndGet();
              responseObserver.onNext("Hello");
              responseObserver.onCompleted();
              dataPlaneHalfCloseLatch.countDown();
            }))
        .build());

    ManagedChannel dataPlaneChannel = grpcCleanup.register(
        InProcessChannelBuilder.forName(uniqueDataPlaneServerName).directExecutor().build());

    CallOptions callOptions = DEFAULT_CALL_OPTIONS.withExecutor(MoreExecutors.directExecutor());
    ClientCall<String, String> proxyCall =
        interceptCall(interceptor, METHOD_SAY_HELLO, callOptions, dataPlaneChannel);
    proxyCall.start(new ClientCall.Listener<String>() {}, new Metadata());

    proxyCall.request(1);
    proxyCall.sendMessage("Trigger EOS");
    proxyCall.halfClose();

    assertThat(dataPlaneHalfCloseLatch.await(5, TimeUnit.SECONDS)).isTrue();
    assertThat(dataPlaneMessages.get()).isEqualTo(1);

    proxyCall.sendMessage("Too late");
    assertThat(dataPlaneMessages.get()).isEqualTo(1);

    // Verify sidecar received Trigger EOS and half-close

    proxyCall.cancel("Cleanup", null);
    channelManager.close();
  }

  @Test
  @SuppressWarnings("unchecked")
  public void givenRequestBodyModeNone_whenSendMessageCalled_thenMessageSentDirectlyToDataPlane()
      throws Exception {
    String uniqueExtProcServerName = "extProc-noneBody-" + InProcessServerBuilder.generateName();
    String uniqueDataPlaneServerName =
        "dataPlane-noneBody-" + InProcessServerBuilder.generateName();
    ExternalProcessor proto = ExternalProcessor.newBuilder()
        .setGrpcService(GrpcService.newBuilder()
            .setGoogleGrpc(GrpcService.GoogleGrpc.newBuilder()
                .setTargetUri("in-process:///" + uniqueExtProcServerName)
                .addChannelCredentialsPlugin(Any.newBuilder()
                    .setTypeUrl("type.googleapis.com/envoy.extensions.grpc_service." 
                + "channel_credentials.insecure.v3.InsecureCredentials")
                    .build())
                .build())
            .build())
        .setProcessingMode(ProcessingMode.newBuilder()
            .setRequestHeaderMode(ProcessingMode.HeaderSendMode.SKIP)
            .setRequestBodyMode(ProcessingMode.BodySendMode.NONE).build())
        .build();
    ConfigOrError<ExternalProcessorFilterConfig> configOrError =
        provider.parseFilterConfig(Any.pack(proto), filterContext);
    assertThat(configOrError.errorDetail).isNull();
    ExternalProcessorFilterConfig filterConfig = configOrError.config;

    final AtomicInteger extProcBodyCount = new AtomicInteger(0);
    ExternalProcessorGrpc.ExternalProcessorImplBase extProcImpl;
    extProcImpl = new ExternalProcessorGrpc.ExternalProcessorImplBase() {
      @Override
      @SuppressWarnings("unchecked")
      public StreamObserver<ProcessingRequest> process(
          final StreamObserver<ProcessingResponse> responseObserver) {
        ((ServerCallStreamObserver<ProcessingResponse>) responseObserver).request(100);
        return new StreamObserver<ProcessingRequest>() {
          @Override
          public void onNext(ProcessingRequest request) {
            if (request.hasRequestBody()) {
              extProcBodyCount.incrementAndGet();
            }
          }

          @Override
          public void onError(Throwable t) {
          }

          @Override
          public void onCompleted() {
            responseObserver.onCompleted();
          }
        };
      }
    };
    grpcCleanup.register(InProcessServerBuilder.forName(uniqueExtProcServerName)
        .addService(extProcImpl)
        .directExecutor()
        .build().start());

    CachedChannelManager channelManager = new CachedChannelManager(config -> {
      return grpcCleanup.register(
          InProcessChannelBuilder.forName(uniqueExtProcServerName).directExecutor().build());
    });

    ExternalProcessorClientInterceptor interceptor = new ExternalProcessorClientInterceptor(
        filterConfig, channelManager, scheduler, FAKE_CONTEXT);

    final AtomicReference<String> receivedBody = new AtomicReference<>();
    final CountDownLatch dataPlaneLatch = new CountDownLatch(1);
    MutableHandlerRegistry uniqueRegistry = new MutableHandlerRegistry();
    grpcCleanup.register(InProcessServerBuilder.forName(uniqueDataPlaneServerName)
        .fallbackHandlerRegistry(uniqueRegistry)
        .directExecutor()
        .build().start());

    uniqueRegistry.addService(ServerServiceDefinition.builder("test.TestService")
        .addMethod(METHOD_SAY_HELLO, ServerCalls.asyncUnaryCall(
            (request, responseObserver) -> {
              receivedBody.set(request);
              responseObserver.onNext("Hello");
              responseObserver.onCompleted();
              dataPlaneLatch.countDown();
            }))
        .build());

    ManagedChannel dataPlaneChannel = grpcCleanup.register(
        InProcessChannelBuilder.forName(uniqueDataPlaneServerName).directExecutor().build());

    CallOptions callOptions = DEFAULT_CALL_OPTIONS.withExecutor(MoreExecutors.directExecutor());
    ClientCall<String, String> proxyCall =
        interceptCall(interceptor, METHOD_SAY_HELLO, callOptions, dataPlaneChannel);

    proxyCall.start(new ClientCall.Listener<String>() {}, new Metadata());
    proxyCall.request(1);
    proxyCall.sendMessage("Hello World");
    proxyCall.halfClose();

    assertThat(dataPlaneLatch.await(5, TimeUnit.SECONDS)).isTrue();
    assertThat(receivedBody.get()).isEqualTo("Hello World");
    assertThat(extProcBodyCount.get()).isEqualTo(0);

    proxyCall.cancel("Cleanup", null);
    channelManager.close();
  }


  // --- Category 8: Response Header Mutation ---

  @Test
  @SuppressWarnings("unchecked")
  public void givenResponseHeaderModeSend_whenExtProcRespondsWithMutatedHeaders_thenSent()
      throws Exception {
    String uniqueExtProcServerName =
        "extProc-resp-headers-" + InProcessServerBuilder.generateName();
    String uniqueDataPlaneServerName =
        "dataPlane-resp-headers-" + InProcessServerBuilder.generateName();
    ExternalProcessor proto = ExternalProcessor.newBuilder()
        .setGrpcService(GrpcService.newBuilder()
            .setGoogleGrpc(GrpcService.GoogleGrpc.newBuilder()
                .setTargetUri("in-process:///" + uniqueExtProcServerName)
                .addChannelCredentialsPlugin(Any.newBuilder()
                    .setTypeUrl("type.googleapis.com/envoy.extensions.grpc_service." 
                + "channel_credentials.insecure.v3.InsecureCredentials")
                    .build())
                .build())
            .build())
        .setProcessingMode(ProcessingMode.newBuilder()
            .setResponseHeaderMode(ProcessingMode.HeaderSendMode.SEND).build())
        .build();
    ConfigOrError<ExternalProcessorFilterConfig> configOrError =
        provider.parseFilterConfig(Any.pack(proto), filterContext);
    assertThat(configOrError.errorDetail).isNull();
    ExternalProcessorFilterConfig filterConfig = configOrError.config;

    Metadata.Key<String> mutatedKey =
        Metadata.Key.of("mutated-header", Metadata.ASCII_STRING_MARSHALLER);

    // External Processor Server
    ExternalProcessorGrpc.ExternalProcessorImplBase extProcImpl;
    extProcImpl = new ExternalProcessorGrpc.ExternalProcessorImplBase() {
      @Override
      @SuppressWarnings("unchecked")
      public StreamObserver<ProcessingRequest> process(
          final StreamObserver<ProcessingResponse> responseObserver) {
        ((ServerCallStreamObserver<ProcessingResponse>) responseObserver).request(100);
        return new StreamObserver<ProcessingRequest>() {
          @Override
          public void onNext(ProcessingRequest request) {
            ProcessingResponse.Builder response = ProcessingResponse.newBuilder();
            if (request.hasRequestHeaders()) {
              response.setRequestHeaders(HeadersResponse.newBuilder()
                  .setResponse(CommonResponse.newBuilder().build())
                  .build());
            } else if (request.hasResponseHeaders()) {
              response.setResponseHeaders(HeadersResponse.newBuilder()
                  .setResponse(CommonResponse.newBuilder()
                      .setHeaderMutation(HeaderMutation.newBuilder()
                          .addSetHeaders(
                              io.envoyproxy.envoy.config.core.v3.HeaderValueOption.newBuilder()
                                  .setHeader(
                                      io.envoyproxy.envoy.config.core.v3.HeaderValue.newBuilder()
                                          .setKey("mutated-header")
                                          .setValue("mutated-value")
                                          .build())
                                  .build())
                          .build())
                      .build())
                  .build());
            }
            responseObserver.onNext(response.build());
          }

          @Override
          public void onError(Throwable t) {
          }

          @Override
          public void onCompleted() {
            responseObserver.onCompleted();
          }
        };
      }
    };
    grpcCleanup.register(InProcessServerBuilder.forName(uniqueExtProcServerName)
        .addService(extProcImpl)
        .directExecutor()
        .build().start());

    CachedChannelManager channelManager = new CachedChannelManager(config -> {
      return grpcCleanup.register(
          InProcessChannelBuilder.forName(uniqueExtProcServerName).directExecutor().build());
    });

    ExternalProcessorClientInterceptor interceptor = new ExternalProcessorClientInterceptor(
        filterConfig, channelManager, scheduler, FAKE_CONTEXT);

    MutableHandlerRegistry uniqueRegistry = new MutableHandlerRegistry();
    grpcCleanup.register(InProcessServerBuilder.forName(uniqueDataPlaneServerName)
        .fallbackHandlerRegistry(uniqueRegistry)
        .directExecutor()
        .build().start());
    uniqueRegistry.addService(ServerInterceptors.intercept(
        ServerServiceDefinition.builder("test.TestService")
            .addMethod(METHOD_SAY_HELLO, ServerCalls.asyncUnaryCall(
                (request, responseObserver) -> {
                  responseObserver.onNext("Hello " + request);
                  responseObserver.onCompleted();
                }))
            .build(),
        new ServerInterceptor() {
          @Override
          public <ReqT, RespT> ServerCall.Listener<ReqT> interceptCall(
              ServerCall<ReqT, RespT> call, Metadata headers, ServerCallHandler<ReqT, RespT> next) {
            call.sendHeaders(new Metadata());
            return next.startCall(call, headers);
          }
        }));

    ManagedChannel dataPlaneChannel = grpcCleanup.register(
        InProcessChannelBuilder.forName(uniqueDataPlaneServerName).directExecutor().build());

    final AtomicReference<Metadata> receivedHeaders = new AtomicReference<>();
    final CountDownLatch headersLatch = new CountDownLatch(1);
    ClientCall.Listener<String> appListener = new ClientCall.Listener<String>() {
      @Override public void onHeaders(Metadata headers) {
        receivedHeaders.set(headers);
        headersLatch.countDown();
      }
    };
    
    CallOptions callOptions = DEFAULT_CALL_OPTIONS.withExecutor(MoreExecutors.directExecutor());
    ClientCall<String, String> proxyCall =
        interceptCall(interceptor, METHOD_SAY_HELLO, callOptions, dataPlaneChannel);
    proxyCall.start(appListener, new Metadata());

    proxyCall.request(1);
    proxyCall.halfClose();

    // Verify application receives mutated response headers
    assertThat(headersLatch.await(5, TimeUnit.SECONDS)).isTrue();
    assertThat(receivedHeaders.get().get(mutatedKey)).isEqualTo("mutated-value");
    
    proxyCall.cancel("Cleanup", null);
    channelManager.close();
  }

  @Test
  @SuppressWarnings("unchecked")
  public void givenResponseHeaderModeSkip_responseHeadersSentDirectlyUpstream()
      throws Exception {
    String uniqueExtProcServerName =
        "extProc-skip-headers-" + InProcessServerBuilder.generateName();
    String uniqueDataPlaneServerName =
        "dataPlane-skip-headers-" + InProcessServerBuilder.generateName();
    ExternalProcessor proto = ExternalProcessor.newBuilder()
        .setGrpcService(GrpcService.newBuilder()
            .setGoogleGrpc(GrpcService.GoogleGrpc.newBuilder()
                .setTargetUri("in-process:///" + uniqueExtProcServerName)
                .addChannelCredentialsPlugin(Any.newBuilder()
                    .setTypeUrl("type.googleapis.com/envoy.extensions.grpc_service." 
                + "channel_credentials.insecure.v3.InsecureCredentials")
                    .build())
                .build())
            .build())
        .setProcessingMode(ProcessingMode.newBuilder()
            .setRequestHeaderMode(ProcessingMode.HeaderSendMode.SEND)
            .setResponseHeaderMode(ProcessingMode.HeaderSendMode.SKIP).build())
        .build();
    ConfigOrError<ExternalProcessorFilterConfig> configOrError =
        provider.parseFilterConfig(Any.pack(proto), filterContext);
    assertThat(configOrError.errorDetail).isNull();
    ExternalProcessorFilterConfig filterConfig = configOrError.config;

    Metadata.Key<String> customKey =
        Metadata.Key.of("custom-response-header", Metadata.ASCII_STRING_MARSHALLER);

    // External Processor Server
    final java.util.concurrent.atomic.AtomicBoolean responseHeadersReceived =
        new java.util.concurrent.atomic.AtomicBoolean(false);
    final java.util.concurrent.CountDownLatch requestHeadersLatch =
        new java.util.concurrent.CountDownLatch(1);
    final CountDownLatch extProcCompletedLatch = new CountDownLatch(1);

    ExternalProcessorGrpc.ExternalProcessorImplBase extProcImpl;
    extProcImpl = new ExternalProcessorGrpc.ExternalProcessorImplBase() {
      @Override
      @SuppressWarnings("unchecked")
      public StreamObserver<ProcessingRequest> process(
          final StreamObserver<ProcessingResponse> responseObserver) {
        ((ServerCallStreamObserver<ProcessingResponse>) responseObserver).request(100);
        return new StreamObserver<ProcessingRequest>() {
          @Override
          public void onNext(ProcessingRequest request) {
            ProcessingResponse.Builder response = ProcessingResponse.newBuilder();
            if (request.hasRequestHeaders()) {
              response.setRequestHeaders(HeadersResponse.newBuilder()
                  .setResponse(CommonResponse.newBuilder().build())
                  .build());
              requestHeadersLatch.countDown();
            } else if (request.hasResponseHeaders()) {
              responseHeadersReceived.set(true);
            }
            responseObserver.onNext(response.build());
          }

          @Override
          public void onError(Throwable t) {
          }

          @Override
          public void onCompleted() {
            responseObserver.onCompleted();
            extProcCompletedLatch.countDown();
          }
        };
      }
    };
    grpcCleanup.register(InProcessServerBuilder.forName(uniqueExtProcServerName)
        .addService(extProcImpl)
        .directExecutor()
        .build().start());

    CachedChannelManager channelManager = new CachedChannelManager(config -> {
      return grpcCleanup.register(
          InProcessChannelBuilder.forName(uniqueExtProcServerName).directExecutor().build());
    });

    ExternalProcessorClientInterceptor interceptor = new ExternalProcessorClientInterceptor(
        filterConfig, channelManager, scheduler, FAKE_CONTEXT);

    MutableHandlerRegistry uniqueRegistry = new MutableHandlerRegistry();
    grpcCleanup.register(InProcessServerBuilder.forName(uniqueDataPlaneServerName)
        .fallbackHandlerRegistry(uniqueRegistry)
        .directExecutor()
        .build().start());
    uniqueRegistry.addService(ServerInterceptors.intercept(
        ServerServiceDefinition.builder("test.TestService")
            .addMethod(METHOD_SAY_HELLO, ServerCalls.asyncUnaryCall(
                (request, responseObserver) -> {
                  responseObserver.onNext("Hello " + request);
                  responseObserver.onCompleted();
                }))
            .build(),
        new ServerInterceptor() {
          @Override
          public <ReqT, RespT> ServerCall.Listener<ReqT> interceptCall(
              ServerCall<ReqT, RespT> call, Metadata headers, ServerCallHandler<ReqT, RespT> next) {
            Metadata responseHeaders = new Metadata();
            responseHeaders.put(customKey, "response-value");
            call.sendHeaders(responseHeaders);
            return next.startCall(call, headers);
          }
        }));

    ManagedChannel dataPlaneChannel = grpcCleanup.register(
        InProcessChannelBuilder.forName(uniqueDataPlaneServerName).directExecutor().build());

    final AtomicReference<Metadata> receivedHeaders = new AtomicReference<>();
    final CountDownLatch headersLatch = new CountDownLatch(1);
    final CountDownLatch appCloseLatch = new CountDownLatch(1);
    ClientCall.Listener<String> appListener = new ClientCall.Listener<String>() {
      @Override public void onHeaders(Metadata headers) {
        receivedHeaders.set(headers);
        headersLatch.countDown();
      }

      @Override public void onClose(Status status, Metadata trailers) {
        appCloseLatch.countDown();
      }
    };
    
    CallOptions callOptions = DEFAULT_CALL_OPTIONS.withExecutor(MoreExecutors.directExecutor());
    ClientCall<String, String> proxyCall =
        interceptCall(interceptor, METHOD_SAY_HELLO, callOptions, dataPlaneChannel);
    proxyCall.start(appListener, new Metadata());

    proxyCall.request(1);
    proxyCall.halfClose();

    // Wait for request headers to be processed
    assertThat(requestHeadersLatch.await(5, TimeUnit.SECONDS)).isTrue();

    // Verify application receives original response headers directly
    assertThat(headersLatch.await(5, TimeUnit.SECONDS)).isTrue();
    assertThat(receivedHeaders.get().get(customKey)).isEqualTo("response-value");

    // Wait for the call to close naturally and the ext_proc stream to complete
    assertThat(appCloseLatch.await(5, TimeUnit.SECONDS)).isTrue();
    assertThat(extProcCompletedLatch.await(5, TimeUnit.SECONDS)).isTrue();
    assertThat(responseHeadersReceived.get()).isFalse();
    
    channelManager.close();
  }


  // --- Category 9: Body Mutation: Inbound/Response (GRPC Mode) ---

  @Test
  @SuppressWarnings("unchecked")
  public void givenResponseBodyModeGrpc_whenOnMessageCalled_thenMessageSentToExtProc()
      throws Exception {
    String uniqueExtProcServerName = InProcessServerBuilder.generateName();
    String uniqueDataPlaneServerName = InProcessServerBuilder.generateName();

    ExternalProcessor proto = ExternalProcessor.newBuilder()
        .setGrpcService(GrpcService.newBuilder()
            .setGoogleGrpc(GrpcService.GoogleGrpc.newBuilder()
                .setTargetUri("in-process:///" + uniqueExtProcServerName)
                .addChannelCredentialsPlugin(Any.newBuilder()
                    .setTypeUrl("type.googleapis.com/envoy.extensions.grpc_service." 
                + "channel_credentials.insecure.v3.InsecureCredentials")
                    .build())
                .build())
            .build())
        .setProcessingMode(ProcessingMode.newBuilder()
            .setRequestHeaderMode(ProcessingMode.HeaderSendMode.SKIP)
            .setResponseHeaderMode(ProcessingMode.HeaderSendMode.SEND)
            .setResponseBodyMode(ProcessingMode.BodySendMode.GRPC)
            .setResponseTrailerMode(ProcessingMode.HeaderSendMode.SEND)
            .build())
        .build();
    ConfigOrError<ExternalProcessorFilterConfig> configOrError =
        provider.parseFilterConfig(Any.pack(proto), filterContext);
    assertThat(configOrError.errorDetail).isNull();
    ExternalProcessorFilterConfig filterConfig = configOrError.config;

    // External Processor Server
    final CountDownLatch sidecarBodyLatch = new CountDownLatch(1);
    final AtomicReference<ProcessingRequest> capturedRequest = new AtomicReference<>();
    ExternalProcessorGrpc.ExternalProcessorImplBase extProcImpl;
    extProcImpl = new ExternalProcessorGrpc.ExternalProcessorImplBase() {
      @Override
      @SuppressWarnings("unchecked")
      public StreamObserver<ProcessingRequest> process(
          final StreamObserver<ProcessingResponse> responseObserver) {
        ((ServerCallStreamObserver<ProcessingResponse>) responseObserver).request(100);
        return new StreamObserver<ProcessingRequest>() {
          @Override
          public void onNext(ProcessingRequest request) {
            if (request.hasRequestHeaders()) {
              responseObserver.onNext(ProcessingResponse.newBuilder()
                  .setRequestHeaders(HeadersResponse.newBuilder().build())
                  .build());
            } else if (request.hasResponseHeaders()) {
              responseObserver.onNext(ProcessingResponse.newBuilder()
                  .setResponseHeaders(HeadersResponse.newBuilder().build())
                  .build());
            } else if (request.hasResponseBody()) {
              if (capturedRequest.get() == null && !request.getResponseBody().getBody().isEmpty()) {
                capturedRequest.set(request);
                sidecarBodyLatch.countDown();
              }
              responseObserver.onNext(ProcessingResponse.newBuilder()
                  .setResponseBody(BodyResponse.newBuilder()
                      .setResponse(CommonResponse.newBuilder()
                          .setBodyMutation(BodyMutation.newBuilder()
                              .setStreamedResponse(StreamedBodyResponse.newBuilder()
                                  .setBody(request.getResponseBody().getBody())
                                  .build())
                              .build())
                          .build())
                      .build())
                  .build());
            } else if (request.hasResponseTrailers()) {
              responseObserver.onNext(ProcessingResponse.newBuilder()
                  .setResponseTrailers(TrailersResponse.newBuilder().build())
                  .build());
            }
          }

          @Override
          public void onError(Throwable t) {
          }

          @Override
          public void onCompleted() {
            responseObserver.onCompleted();
          }
        };
      }
    };
    grpcCleanup.register(InProcessServerBuilder.forName(uniqueExtProcServerName)
        .addService(extProcImpl)
        .directExecutor()
        .build().start());
    fakeClock.forwardTime(1, TimeUnit.SECONDS);

    CachedChannelManager channelManager = new CachedChannelManager(config -> {
      return grpcCleanup.register(
          InProcessChannelBuilder.forName(uniqueExtProcServerName).executor(scheduler).build());
    });

    ExternalProcessorClientInterceptor interceptor = new ExternalProcessorClientInterceptor(
        filterConfig, channelManager, scheduler, FAKE_CONTEXT);

    // Data Plane Server
    MutableHandlerRegistry dataPlaneRegistry = new MutableHandlerRegistry();
    grpcCleanup.register(InProcessServerBuilder.forName(uniqueDataPlaneServerName)
        .fallbackHandlerRegistry(dataPlaneRegistry)
        .executor(scheduler)
        .build().start());
    fakeClock.forwardTime(1, TimeUnit.SECONDS);

    dataPlaneRegistry.addService(ServerServiceDefinition.builder("test.TestService")
        .addMethod(METHOD_SAY_HELLO, ServerCalls.asyncUnaryCall(
            (request, responseObserver) -> {
              responseObserver.onNext("Server Message");
              responseObserver.onCompleted();
            }))
        .build());

    ManagedChannel dataPlaneChannel = grpcCleanup.register(
        InProcessChannelBuilder.forName(uniqueDataPlaneServerName).executor(scheduler).build());

    final CountDownLatch appMessageLatch = new CountDownLatch(1);
    final CountDownLatch appCloseLatch = new CountDownLatch(1);
    CallOptions callOptions = DEFAULT_CALL_OPTIONS.withExecutor(scheduler);
    ClientCall<String, String> proxyCall =
        interceptCall(interceptor, METHOD_SAY_HELLO, callOptions, dataPlaneChannel);
    proxyCall.start(new ClientCall.Listener<String>() {
      @Override
      public void onMessage(String message) {
        appMessageLatch.countDown();
      }

      @Override
      public void onClose(Status status, Metadata trailers) {
        appCloseLatch.countDown();
      }
    }, new Metadata());
    fakeClock.forwardTime(1, TimeUnit.SECONDS);

    proxyCall.request(1);
    proxyCall.sendMessage("Hello");
    proxyCall.halfClose();

    long startTime = System.currentTimeMillis();
    while (sidecarBodyLatch.getCount() > 0 && System.currentTimeMillis() - startTime < 5000) {
      fakeClock.forwardTime(1, TimeUnit.SECONDS);
      Thread.sleep(10);
    }
    assertThat(capturedRequest.get().getResponseBody().getBody().toStringUtf8())
        .isEqualTo("Server Message");

    while ((appMessageLatch.getCount() > 0 || appCloseLatch.getCount() > 0)
        && System.currentTimeMillis() - startTime < 5000) {
      fakeClock.forwardTime(1, TimeUnit.SECONDS);
      Thread.sleep(10);
    }

    proxyCall.cancel("Cleanup", null);
    channelManager.close();
  }

  @Test
  @SuppressWarnings("unchecked")
  public void givenResponseBodyModeGrpc_whenExtProcRespondsWithMutatedBody_thenMutatedDelivered()
      throws Exception {
    final String uniqueExtProcServerName = InProcessServerBuilder.generateName();
    final String uniqueDataPlaneServerName = InProcessServerBuilder.generateName();

    ExternalProcessor proto = ExternalProcessor.newBuilder()
        .setGrpcService(GrpcService.newBuilder()
            .setGoogleGrpc(GrpcService.GoogleGrpc.newBuilder()
                .setTargetUri("in-process:///" + uniqueExtProcServerName)
                .addChannelCredentialsPlugin(Any.newBuilder()
                    .setTypeUrl("type.googleapis.com/envoy.extensions.grpc_service." 
                + "channel_credentials.insecure.v3.InsecureCredentials")
                    .build())
                .build())
            .build())
        .setProcessingMode(ProcessingMode.newBuilder()
            .setRequestHeaderMode(ProcessingMode.HeaderSendMode.SKIP)
            .setResponseHeaderMode(ProcessingMode.HeaderSendMode.SEND)
            .setResponseBodyMode(ProcessingMode.BodySendMode.GRPC)
            .setResponseTrailerMode(ProcessingMode.HeaderSendMode.SEND)
            .build())
        .build();
    ExternalProcessorFilterConfig filterConfig =
        provider.parseFilterConfig(Any.pack(proto), filterContext).config;

    // External Processor Server
    MutableHandlerRegistry extProcRegistry = new MutableHandlerRegistry();
    final CountDownLatch sidecarBodyLatch = new CountDownLatch(1);
    ExternalProcessorGrpc.ExternalProcessorImplBase extProcImpl;
    extProcImpl = new ExternalProcessorGrpc.ExternalProcessorImplBase() {
      @Override
      @SuppressWarnings("unchecked")
      public StreamObserver<ProcessingRequest> process(
          final StreamObserver<ProcessingResponse> responseObserver) {
        ((ServerCallStreamObserver<ProcessingResponse>) responseObserver).request(100);
        return new StreamObserver<ProcessingRequest>() {
          @Override
          public void onNext(ProcessingRequest request) {
            if (request.hasRequestHeaders()) {
              responseObserver.onNext(ProcessingResponse.newBuilder()
                  .setRequestHeaders(HeadersResponse.newBuilder().build())
                  .build());
            } else if (request.hasResponseHeaders()) {
              responseObserver.onNext(ProcessingResponse.newBuilder()
                  .setResponseHeaders(HeadersResponse.newBuilder().build())
                  .build());
            } else if (request.hasResponseBody()) {
              responseObserver.onNext(ProcessingResponse.newBuilder()
                  .setResponseBody(BodyResponse.newBuilder()
                      .setResponse(CommonResponse.newBuilder()
                          .setBodyMutation(BodyMutation.newBuilder()
                              .setStreamedResponse(StreamedBodyResponse.newBuilder()
                                  .setBody(ByteString.copyFromUtf8("Mutated Server"))
                                  .build())
                              .build())
                          .build())
                      .build())
                  .build());
              sidecarBodyLatch.countDown();
            } else if (request.hasResponseTrailers()) {
              responseObserver.onNext(ProcessingResponse.newBuilder()
                  .setResponseTrailers(TrailersResponse.newBuilder().build())
                  .build());
            }
          }

          @Override
          public void onError(Throwable t) {
          }

          @Override
          public void onCompleted() {
            responseObserver.onCompleted();
          }
        };
      }
    };
    extProcRegistry.addService(extProcImpl);
    grpcCleanup.register(InProcessServerBuilder.forName(uniqueExtProcServerName)
        .fallbackHandlerRegistry(extProcRegistry)
        .executor(scheduler)
        .build().start());
    fakeClock.forwardTime(1, TimeUnit.SECONDS);

    CachedChannelManager channelManager = new CachedChannelManager(config -> {
      return grpcCleanup.register(
          InProcessChannelBuilder.forName(uniqueExtProcServerName).executor(scheduler).build());
    });

    ExternalProcessorClientInterceptor interceptor = new ExternalProcessorClientInterceptor(
        filterConfig, channelManager, scheduler, FAKE_CONTEXT);

    // Data Plane Server
    MutableHandlerRegistry dataPlaneRegistry = new MutableHandlerRegistry();
    grpcCleanup.register(InProcessServerBuilder.forName(uniqueDataPlaneServerName)
        .fallbackHandlerRegistry(dataPlaneRegistry)
        .executor(scheduler)
        .build().start());
    fakeClock.forwardTime(1, TimeUnit.SECONDS);

    dataPlaneRegistry.addService(ServerServiceDefinition.builder("test.TestService")
        .addMethod(METHOD_SAY_HELLO, ServerCalls.asyncUnaryCall(
            (request, responseObserver) -> {
              responseObserver.onNext("Original");
              responseObserver.onCompleted();
            }))
        .build());

    ManagedChannel dataPlaneChannel = grpcCleanup.register(
        InProcessChannelBuilder.forName(uniqueDataPlaneServerName)
            .executor(scheduler)
            .build());

    final CountDownLatch appMessageLatch = new CountDownLatch(1);
    final CountDownLatch appCloseLatch = new CountDownLatch(1);
    final AtomicReference<String> capturedMessage = new AtomicReference<>();

    CallOptions callOptions = DEFAULT_CALL_OPTIONS.withExecutor(scheduler);
    ClientCall<String, String> proxyCall =
        interceptCall(interceptor, METHOD_SAY_HELLO, callOptions, dataPlaneChannel);
    proxyCall.start(new ClientCall.Listener<String>() {
      @Override
      public void onMessage(String message) {
        capturedMessage.set(message);
        appMessageLatch.countDown();
      }

      @Override
      public void onClose(Status status, Metadata trailers) {
        appCloseLatch.countDown();
      }
    }, new Metadata());
    fakeClock.forwardTime(1, TimeUnit.SECONDS);

    proxyCall.request(1);
    proxyCall.sendMessage("Hello");
    proxyCall.halfClose();

    long startTime = System.currentTimeMillis();
    while (sidecarBodyLatch.getCount() > 0 && System.currentTimeMillis() - startTime < 5000) {
      fakeClock.forwardTime(1, TimeUnit.SECONDS);
      Thread.sleep(10);
    }
    while (appMessageLatch.getCount() > 0 && System.currentTimeMillis() - startTime < 5000) {
      fakeClock.forwardTime(1, TimeUnit.SECONDS);
      Thread.sleep(10);
    }
    assertThat(capturedMessage.get()).isEqualTo("Mutated Server");
    while (appCloseLatch.getCount() > 0 && System.currentTimeMillis() - startTime < 5000) {
      fakeClock.forwardTime(1, TimeUnit.SECONDS);
      Thread.sleep(10);
    }

    proxyCall.cancel("Cleanup", null);
    channelManager.close();
  }


  // --- Category 10: Response Trailers ---

  @Test
  public void
      givenResponseTrailerModeSend_whenCallCloses_thenTrailersAndStatusPropagated()
          throws Exception {
    String uniqueExtProcServerName = InProcessServerBuilder.generateName();
    String uniqueDataPlaneServerName = InProcessServerBuilder.generateName();

    final CountDownLatch sidecarLatch = new CountDownLatch(1);
    final AtomicReference<ProcessingRequest> capturedRequest = new AtomicReference<>();

    ExternalProcessorGrpc.ExternalProcessorImplBase extProcImpl =
        new ExternalProcessorGrpc.ExternalProcessorImplBase() {
          @Override
          public StreamObserver<ProcessingRequest> process(
              final StreamObserver<ProcessingResponse> responseObserver) {
            ((ServerCallStreamObserver<ProcessingResponse>) responseObserver).request(100);
            return new StreamObserver<ProcessingRequest>() {
              private boolean responseCompleted;

              private void completeResponse() {
                if (!responseCompleted) {
                  responseCompleted = true;
                  responseObserver.onCompleted();
                }
              }

              @Override
              public void onNext(ProcessingRequest request) {
                if (request.hasResponseTrailers()) {
                  capturedRequest.set(request);
                  responseObserver.onNext(ProcessingResponse.newBuilder()
                      .setResponseTrailers(TrailersResponse.newBuilder()
                          .setHeaderMutation(HeaderMutation.newBuilder()
                              .addSetHeaders(HeaderValueOption.newBuilder()
                                  .setHeader(HeaderValue.newBuilder()
                                      .setKey("x-extproc-trailer")
                                      .setValue("mutated")
                                      .build())
                                  .build())
                              .build())
                          .build())
                      .build());
                  sidecarLatch.countDown();
                  completeResponse();
                } else if (request.hasRequestHeaders()) {
                  responseObserver.onNext(ProcessingResponse.newBuilder()
                      .setRequestHeaders(HeadersResponse.newBuilder().build())
                      .build());
                } else if (request.hasResponseHeaders()) {
                  responseObserver.onNext(ProcessingResponse.newBuilder()
                      .setResponseHeaders(HeadersResponse.newBuilder().build())
                      .build());
                }
              }

              @Override
              public void onError(Throwable t) {}

              @Override
              public void onCompleted() {
                completeResponse();
              }
            };
          }
        };

    grpcCleanup.register(InProcessServerBuilder.forName(uniqueExtProcServerName)
        .addService(extProcImpl)
        .executor(Executors.newSingleThreadExecutor())
        .build().start());

    ExternalProcessor proto = createBaseProto(uniqueExtProcServerName)
        .setProcessingMode(ProcessingMode.newBuilder()
            .setResponseTrailerMode(ProcessingMode.HeaderSendMode.SEND)
            .build())
        .build();
    ExternalProcessorFilterConfig filterConfig =
        provider.parseFilterConfig(Any.pack(proto), filterContext).config;

    CachedChannelManager channelManager = new CachedChannelManager(config -> {
      return grpcCleanup.register(InProcessChannelBuilder.forName(uniqueExtProcServerName)
          .executor(Executors.newSingleThreadExecutor())
          .build());
    });
    ExternalProcessorClientInterceptor interceptor = new ExternalProcessorClientInterceptor(
        filterConfig, channelManager, scheduler, FAKE_CONTEXT);

    // Data Plane Server returning specific status and trailer
    MutableHandlerRegistry uniqueDataPlaneRegistry = new MutableHandlerRegistry();
    uniqueDataPlaneRegistry.addService(ServerInterceptors.intercept(
        ServerServiceDefinition.builder("test.TestService")
            .addMethod(METHOD_SAY_HELLO, ServerCalls.asyncUnaryCall((request, responseObserver) -> {
              responseObserver.onNext("Hello");
              responseObserver.onCompleted();
            })).build(),
        new ServerInterceptor() {
          @Override
          public <ReqT, RespT> ServerCall.Listener<ReqT> interceptCall(
              ServerCall<ReqT, RespT> call, Metadata headers, ServerCallHandler<ReqT, RespT> next) {
            return next.startCall(
                new io.grpc.ForwardingServerCall.SimpleForwardingServerCall<ReqT, RespT>(call) {
                  @Override
                  public void close(Status status, Metadata trailers) {
                    trailers.put(
                        Metadata.Key.of("x-dataplane-trailer", Metadata.ASCII_STRING_MARSHALLER),
                        "original");
                    super.close(
                        Status.INVALID_ARGUMENT.withDescription("Custom DataPlane Error"),
                        trailers);
                  }
                }, headers);
          }
        }));

    grpcCleanup.register(InProcessServerBuilder.forName(uniqueDataPlaneServerName)
        .fallbackHandlerRegistry(uniqueDataPlaneRegistry)
        .executor(Executors.newSingleThreadExecutor())
        .build().start());

    ManagedChannel dataPlaneChannel = grpcCleanup.register(
        InProcessChannelBuilder.forName(uniqueDataPlaneServerName)
            .executor(Executors.newSingleThreadExecutor())
            .build());

    final CountDownLatch appCloseLatch = new CountDownLatch(1);
    final AtomicReference<Status> capturedStatus = new AtomicReference<>();
    final AtomicReference<Metadata> capturedTrailers = new AtomicReference<>();

    ClientCall<String, String> proxyCall = interceptCall(
        interceptor,
        METHOD_SAY_HELLO,
        DEFAULT_CALL_OPTIONS.withExecutor(MoreExecutors.directExecutor()),
        dataPlaneChannel);

    proxyCall.start(new ClientCall.Listener<String>() {
      @Override
      public void onClose(Status status, Metadata trailers) {
        capturedStatus.set(status);
        capturedTrailers.set(trailers);
        appCloseLatch.countDown();
      }
    }, new Metadata());

    proxyCall.request(1);
    proxyCall.sendMessage("test");
    proxyCall.halfClose();

    assertThat(sidecarLatch.await(5, TimeUnit.SECONDS)).isTrue();
    assertThat(appCloseLatch.await(5, TimeUnit.SECONDS)).isTrue();

    // Verify status was propagated correctly
    assertThat(capturedStatus.get().getCode()).isEqualTo(Status.Code.INVALID_ARGUMENT);
    assertThat(capturedStatus.get().getDescription()).isEqualTo("Custom DataPlane Error");

    // Verify trailers contain both dataplane trailer and mutated extproc trailer
    Metadata finalTrailers = capturedTrailers.get();
    assertThat(finalTrailers.get(
        Metadata.Key.of("x-dataplane-trailer", Metadata.ASCII_STRING_MARSHALLER)))
        .isEqualTo("original");
    assertThat(finalTrailers.get(
        Metadata.Key.of("x-extproc-trailer", Metadata.ASCII_STRING_MARSHALLER)))
        .isEqualTo("mutated");

    channelManager.close();
  }

  @Test
  public void givenResponseTrailerModeSend_whenCallCloses_thenResponseTrailersSentToExtProc()
      throws Exception {
    String uniqueExtProcServerName = InProcessServerBuilder.generateName();
    String uniqueDataPlaneServerName = InProcessServerBuilder.generateName();

    final CountDownLatch sidecarLatch = new CountDownLatch(1);
    final AtomicReference<ProcessingRequest> capturedRequest = new AtomicReference<>();

    ExternalProcessorGrpc.ExternalProcessorImplBase extProcImpl;
    extProcImpl = new ExternalProcessorGrpc.ExternalProcessorImplBase() {
      @Override
      public StreamObserver<ProcessingRequest> process(
          final StreamObserver<ProcessingResponse> responseObserver) {
        ((ServerCallStreamObserver<ProcessingResponse>) responseObserver).request(100);
        return new StreamObserver<ProcessingRequest>() {
          private boolean responseCompleted;

          private void completeResponse() {
            if (!responseCompleted) {
              responseCompleted = true;
              responseObserver.onCompleted();
            }
          }

          @Override
          public void onNext(ProcessingRequest request) {
            if (request.hasResponseTrailers()) {
              capturedRequest.set(request);
              responseObserver.onNext(ProcessingResponse.newBuilder()
                  .setResponseTrailers(TrailersResponse.newBuilder().build())
                  .build());
              sidecarLatch.countDown();
              completeResponse();
            } else if (request.hasRequestHeaders()) {
              responseObserver.onNext(ProcessingResponse.newBuilder()
                  .setRequestHeaders(HeadersResponse.newBuilder().build())
                  .build());
            } else if (request.hasResponseHeaders()) {
              responseObserver.onNext(ProcessingResponse.newBuilder()
                  .setResponseHeaders(HeadersResponse.newBuilder().build())
                  .build());
            }
          }

          @Override
          public void onError(Throwable t) {
          }

          @Override
          public void onCompleted() {
            completeResponse();
          }
        };
      }
    };
    grpcCleanup.register(InProcessServerBuilder.forName(uniqueExtProcServerName)
        .addService(extProcImpl)
        .executor(Executors.newSingleThreadExecutor())
        .build()
        .start());

    ExternalProcessor proto = createBaseProto(uniqueExtProcServerName)
        .setProcessingMode(ProcessingMode.newBuilder()
            .setResponseTrailerMode(ProcessingMode.HeaderSendMode.SEND)
            .build())
        .build();
    ExternalProcessorFilterConfig filterConfig =
        provider.parseFilterConfig(Any.pack(proto), filterContext).config;

    CachedChannelManager channelManager = new CachedChannelManager(config -> {
      return grpcCleanup.register(
          InProcessChannelBuilder.forName(uniqueExtProcServerName)
              .executor(Executors.newSingleThreadExecutor())
              .build());
    });
    ExternalProcessorClientInterceptor interceptor = new ExternalProcessorClientInterceptor(
        filterConfig, channelManager, scheduler, FAKE_CONTEXT);

    // Improved Data Plane Server with trailers
    MutableHandlerRegistry uniqueDataPlaneRegistry = new MutableHandlerRegistry();
    uniqueDataPlaneRegistry.addService(ServerInterceptors.intercept(
        ServerServiceDefinition.builder("test.TestService")
            .addMethod(METHOD_SAY_HELLO, ServerCalls.asyncUnaryCall((request, responseObserver) -> {
              responseObserver.onNext("Hello");
              responseObserver.onCompleted();
            })).build(),
        new ServerInterceptor() {
          @Override
          public <ReqT, RespT> ServerCall.Listener<ReqT> interceptCall(
              ServerCall<ReqT, RespT> call, Metadata headers, ServerCallHandler<ReqT, RespT> next) {
            return next.startCall(
                new io.grpc.ForwardingServerCall.SimpleForwardingServerCall<ReqT, RespT>(call) {
                  @Override
                  public void close(Status status, Metadata trailers) {
                    trailers.put(
                        Metadata.Key.of("x-trailer", Metadata.ASCII_STRING_MARSHALLER), "val");
                    super.close(status, trailers);
                  }
                }, headers);
          }
        }));

    grpcCleanup.register(InProcessServerBuilder.forName(uniqueDataPlaneServerName)
        .fallbackHandlerRegistry(uniqueDataPlaneRegistry)
        .executor(Executors.newSingleThreadExecutor())
        .build().start());

    ManagedChannel dataPlaneChannel =
        grpcCleanup.register(
            InProcessChannelBuilder.forName(uniqueDataPlaneServerName)
                .executor(Executors.newSingleThreadExecutor())
                .build());

    final CountDownLatch callLatch = new CountDownLatch(1);
    ClientCall<String, String> proxyCall =
        interceptCall(interceptor, 
            METHOD_SAY_HELLO,
            DEFAULT_CALL_OPTIONS.withExecutor(MoreExecutors.directExecutor()),
            dataPlaneChannel);
    proxyCall.start(new ClientCall.Listener<String>() {
      @Override
      public void onClose(Status status, Metadata trailers) {
        callLatch.countDown();
      }
    }, new Metadata());
    proxyCall.request(1);
    proxyCall.sendMessage("test");
    proxyCall.halfClose();

    assertThat(sidecarLatch.await(10, TimeUnit.SECONDS)).isTrue();
    assertThat(callLatch.await(10, TimeUnit.SECONDS)).isTrue();
    assertThat(capturedRequest.get().hasResponseTrailers()).isTrue();
    assertThat(capturedRequest.get().getResponseTrailers().getTrailers().getHeadersList())
        .isNotEmpty();
    
    channelManager.close();
  }

  @Test
  public void givenResponseTrailerModeDefault_whenCallCloses_thenResponseTrailersNotSentToExtProc()
      throws Exception {
    String uniqueExtProcServerName = InProcessServerBuilder.generateName();
    String uniqueDataPlaneServerName = InProcessServerBuilder.generateName();

    final AtomicInteger sidecarTrailerCount = new AtomicInteger(0);
    final CountDownLatch sidecarLatch = new CountDownLatch(1);
    final CountDownLatch sidecarHeadersLatch = new CountDownLatch(1);
    final CountDownLatch extProcCompletedLatch = new CountDownLatch(1);

    ExternalProcessorGrpc.ExternalProcessorImplBase extProcImpl;
    extProcImpl = new ExternalProcessorGrpc.ExternalProcessorImplBase() {
      @Override
      public StreamObserver<ProcessingRequest> process(
          final StreamObserver<ProcessingResponse> responseObserver) {
        ((ServerCallStreamObserver<ProcessingResponse>) responseObserver).request(100);
        return new StreamObserver<ProcessingRequest>() {
          private boolean responseCompleted;

          private void completeResponse() {
            if (!responseCompleted) {
              responseCompleted = true;
              responseObserver.onCompleted();
            }
          }

          @Override
          public void onNext(ProcessingRequest request) {
            if (request.hasResponseTrailers()) {
              sidecarTrailerCount.incrementAndGet();
            } else if (request.hasRequestHeaders()) {
              responseObserver.onNext(ProcessingResponse.newBuilder()
                  .setRequestHeaders(HeadersResponse.newBuilder().build())
                  .build());
              sidecarLatch.countDown();
            } else if (request.hasResponseHeaders()) {
              responseObserver.onNext(ProcessingResponse.newBuilder()
                  .setResponseHeaders(HeadersResponse.newBuilder().build())
                  .build());
              sidecarHeadersLatch.countDown();
            }
          }

          @Override
          public void onError(Throwable t) {
          }

          @Override
          public void onCompleted() {
            completeResponse();
            extProcCompletedLatch.countDown();
          }
        };
      }
    };
    grpcCleanup.register(InProcessServerBuilder.forName(uniqueExtProcServerName)
        .addService(extProcImpl)
        .executor(Executors.newSingleThreadExecutor())
        .build()
        .start());

    // DEFAULT mode for trailers (interpreted as SKIP)
    ExternalProcessor proto = createBaseProto(uniqueExtProcServerName)
        .setProcessingMode(ProcessingMode.newBuilder()
            .setResponseTrailerMode(ProcessingMode.HeaderSendMode.DEFAULT)
            .build())
        .build();
    ExternalProcessorFilterConfig filterConfig =
        provider.parseFilterConfig(Any.pack(proto), filterContext).config;

    CachedChannelManager channelManager = new CachedChannelManager(config -> {
      return grpcCleanup.register(
          InProcessChannelBuilder.forName(uniqueExtProcServerName)
              .executor(Executors.newSingleThreadExecutor())
              .build());
    });
    ExternalProcessorClientInterceptor interceptor = new ExternalProcessorClientInterceptor(
        filterConfig, channelManager, scheduler, FAKE_CONTEXT);

    MutableHandlerRegistry uniqueDataPlaneRegistry = new MutableHandlerRegistry();
    uniqueDataPlaneRegistry.addService(ServerInterceptors.intercept(
        ServerServiceDefinition.builder("test.TestService")
            .addMethod(METHOD_SAY_HELLO, ServerCalls.asyncUnaryCall((request, responseObserver) -> {
              responseObserver.onNext("Hello");
              responseObserver.onCompleted();
            })).build(),
        new ServerInterceptor() {
          @Override
          public <ReqT, RespT> ServerCall.Listener<ReqT> interceptCall(
              ServerCall<ReqT, RespT> call, Metadata headers, ServerCallHandler<ReqT, RespT> next) {
            return next.startCall(
                new io.grpc.ForwardingServerCall.SimpleForwardingServerCall<ReqT, RespT>(call) {
                  @Override
                  public void close(Status status, Metadata trailers) {
                    trailers.put(
                        Metadata.Key.of("x-dataplane-trailer", Metadata.ASCII_STRING_MARSHALLER),
                        "original");
                    super.close(
                        Status.INVALID_ARGUMENT.withDescription("Custom DataPlane Error"),
                        trailers);
                  }
                }, headers);
          }
        }));
    
    grpcCleanup.register(InProcessServerBuilder.forName(uniqueDataPlaneServerName)
        .fallbackHandlerRegistry(uniqueDataPlaneRegistry)
        .executor(Executors.newSingleThreadExecutor())
        .build().start());
         
    ManagedChannel dataPlaneChannel =
        grpcCleanup.register(
            InProcessChannelBuilder.forName(uniqueDataPlaneServerName)
                .executor(Executors.newSingleThreadExecutor())
                .build());

    final CountDownLatch appCloseLatch = new CountDownLatch(1);
    final AtomicReference<Status> capturedStatus = new AtomicReference<>();
    final AtomicReference<Metadata> capturedTrailers = new AtomicReference<>();

    ClientCall<String, String> proxyCall =
        interceptCall(interceptor, 
            METHOD_SAY_HELLO,
            DEFAULT_CALL_OPTIONS.withExecutor(MoreExecutors.directExecutor()),
            dataPlaneChannel);
    proxyCall.start(new ClientCall.Listener<String>() {
      @Override
      public void onClose(Status status, Metadata trailers) {
        capturedStatus.set(status);
        capturedTrailers.set(trailers);
        appCloseLatch.countDown();
      }
    }, new Metadata());
    proxyCall.request(1);
    proxyCall.sendMessage("test");
    proxyCall.halfClose();

    assertThat(sidecarLatch.await(10, TimeUnit.SECONDS)).isTrue();
    assertThat(sidecarHeadersLatch.await(10, TimeUnit.SECONDS)).isTrue();
    assertThat(appCloseLatch.await(10, TimeUnit.SECONDS)).isTrue();
    // Wait for the ext_proc stream to complete
    assertThat(extProcCompletedLatch.await(5, TimeUnit.SECONDS)).isTrue();
    assertThat(sidecarTrailerCount.get()).isEqualTo(0);

    // Verify status was propagated correctly
    assertThat(capturedStatus.get().getCode()).isEqualTo(Status.Code.INVALID_ARGUMENT);
    assertThat(capturedStatus.get().getDescription()).isEqualTo("Custom DataPlane Error");

    // Verify trailers contain dataplane trailer
    Metadata finalTrailers = capturedTrailers.get();
    assertThat(finalTrailers.get(
        Metadata.Key.of("x-dataplane-trailer", Metadata.ASCII_STRING_MARSHALLER)))
        .isEqualTo("original");
    
    channelManager.close();
  }

  @Test
  public void givenResponseTrailerModeSkip_whenCallCloses_thenResponseTrailersNotSentToExtProc()
      throws Exception {
    String uniqueExtProcServerName = InProcessServerBuilder.generateName();
    String uniqueDataPlaneServerName = InProcessServerBuilder.generateName();

    final AtomicInteger sidecarTrailerCount = new AtomicInteger(0);
    final CountDownLatch sidecarLatch = new CountDownLatch(1);
    final CountDownLatch sidecarHeadersLatch = new CountDownLatch(1);
    final CountDownLatch extProcCompletedLatch = new CountDownLatch(1);

    ExternalProcessorGrpc.ExternalProcessorImplBase extProcImpl;
    extProcImpl = new ExternalProcessorGrpc.ExternalProcessorImplBase() {
      @Override
      public StreamObserver<ProcessingRequest> process(
          final StreamObserver<ProcessingResponse> responseObserver) {
        ((ServerCallStreamObserver<ProcessingResponse>) responseObserver).request(100);
        return new StreamObserver<ProcessingRequest>() {
          private boolean responseCompleted;

          private void completeResponse() {
            if (!responseCompleted) {
              responseCompleted = true;
              responseObserver.onCompleted();
            }
          }

          @Override
          public void onNext(ProcessingRequest request) {
            if (request.hasResponseTrailers()) {
              sidecarTrailerCount.incrementAndGet();
            } else if (request.hasRequestHeaders()) {
              responseObserver.onNext(ProcessingResponse.newBuilder()
                  .setRequestHeaders(HeadersResponse.newBuilder().build())
                  .build());
              sidecarLatch.countDown();
            } else if (request.hasResponseHeaders()) {
              responseObserver.onNext(ProcessingResponse.newBuilder()
                  .setResponseHeaders(HeadersResponse.newBuilder().build())
                  .build());
              sidecarHeadersLatch.countDown();
            }
          }

          @Override
          public void onError(Throwable t) {
          }

          @Override
          public void onCompleted() {
            completeResponse();
            extProcCompletedLatch.countDown();
          }
        };
      }
    };
    grpcCleanup.register(InProcessServerBuilder.forName(uniqueExtProcServerName)
        .addService(extProcImpl)
        .executor(Executors.newSingleThreadExecutor())
        .build()
        .start());

    // SKIP mode for trailers
    ExternalProcessor proto = createBaseProto(uniqueExtProcServerName)
        .setProcessingMode(ProcessingMode.newBuilder()
            .setResponseTrailerMode(ProcessingMode.HeaderSendMode.SKIP)
            .build())
        .build();
    ExternalProcessorFilterConfig filterConfig =
        provider.parseFilterConfig(Any.pack(proto), filterContext).config;

    CachedChannelManager channelManager = new CachedChannelManager(config -> {
      return grpcCleanup.register(
          InProcessChannelBuilder.forName(uniqueExtProcServerName)
              .executor(Executors.newSingleThreadExecutor())
              .build());
    });
    ExternalProcessorClientInterceptor interceptor = new ExternalProcessorClientInterceptor(
        filterConfig, channelManager, scheduler, FAKE_CONTEXT);

    MutableHandlerRegistry uniqueDataPlaneRegistry = new MutableHandlerRegistry();
    uniqueDataPlaneRegistry.addService(ServerInterceptors.intercept(
        ServerServiceDefinition.builder("test.TestService")
            .addMethod(METHOD_SAY_HELLO, ServerCalls.asyncUnaryCall((request, responseObserver) -> {
              responseObserver.onNext("Hello");
              responseObserver.onCompleted();
            })).build(),
        new ServerInterceptor() {
          @Override
          public <ReqT, RespT> ServerCall.Listener<ReqT> interceptCall(
              ServerCall<ReqT, RespT> call, Metadata headers, ServerCallHandler<ReqT, RespT> next) {
            return next.startCall(
                new io.grpc.ForwardingServerCall.SimpleForwardingServerCall<ReqT, RespT>(call) {
                  @Override
                  public void close(Status status, Metadata trailers) {
                    trailers.put(
                        Metadata.Key.of("x-dataplane-trailer", Metadata.ASCII_STRING_MARSHALLER),
                        "original");
                    super.close(
                        Status.INVALID_ARGUMENT.withDescription("Custom DataPlane Error"),
                        trailers);
                  }
                }, headers);
          }
        }));
    
    grpcCleanup.register(InProcessServerBuilder.forName(uniqueDataPlaneServerName)
        .fallbackHandlerRegistry(uniqueDataPlaneRegistry)
        .executor(Executors.newSingleThreadExecutor())
        .build().start());
         
    ManagedChannel dataPlaneChannel =
        grpcCleanup.register(
            InProcessChannelBuilder.forName(uniqueDataPlaneServerName)
                .executor(Executors.newSingleThreadExecutor())
                .build());

    final CountDownLatch appCloseLatch = new CountDownLatch(1);
    final AtomicReference<Status> capturedStatus = new AtomicReference<>();
    final AtomicReference<Metadata> capturedTrailers = new AtomicReference<>();

    ClientCall<String, String> proxyCall =
        interceptCall(interceptor, 
            METHOD_SAY_HELLO,
            DEFAULT_CALL_OPTIONS.withExecutor(MoreExecutors.directExecutor()),
            dataPlaneChannel);
    proxyCall.start(new ClientCall.Listener<String>() {
      @Override
      public void onClose(Status status, Metadata trailers) {
        capturedStatus.set(status);
        capturedTrailers.set(trailers);
        appCloseLatch.countDown();
      }
    }, new Metadata());
    proxyCall.request(1);
    proxyCall.sendMessage("test");
    proxyCall.halfClose();

    assertThat(sidecarLatch.await(10, TimeUnit.SECONDS)).isTrue();
    assertThat(sidecarHeadersLatch.await(10, TimeUnit.SECONDS)).isTrue();
    assertThat(appCloseLatch.await(10, TimeUnit.SECONDS)).isTrue();
    // Wait for the ext_proc stream to complete
    assertThat(extProcCompletedLatch.await(5, TimeUnit.SECONDS)).isTrue();
    assertThat(sidecarTrailerCount.get()).isEqualTo(0);

    // Verify status was propagated correctly
    assertThat(capturedStatus.get().getCode()).isEqualTo(Status.Code.INVALID_ARGUMENT);
    assertThat(capturedStatus.get().getDescription()).isEqualTo("Custom DataPlane Error");

    // Verify trailers contain dataplane trailer
    Metadata finalTrailers = capturedTrailers.get();
    assertThat(finalTrailers.get(
        Metadata.Key.of("x-dataplane-trailer", Metadata.ASCII_STRING_MARSHALLER)))
        .isEqualTo("original");
    
    channelManager.close();
  }

  // --- Category 11: Trailers-only response handling ---

  @Test
  public void
      givenResponseHeaderModeSend_whenTrailersOnlyReceived_thenResponseHeadersSentToExtProc()
      throws Exception {
    String myExtProcServerName = InProcessServerBuilder.generateName();
    final AtomicReference<io.envoyproxy.envoy.service.ext_proc.v3.ProcessingRequest>
        capturedResponseHeadersRequest = new AtomicReference<>();
    final CountDownLatch sidecarLatch = new CountDownLatch(1);

    class MyExtProcImpl extends io.envoyproxy.envoy.service.ext_proc.v3.ExternalProcessorGrpc
        .ExternalProcessorImplBase {
      @Override
      public io.grpc.stub.StreamObserver<
              io.envoyproxy.envoy.service.ext_proc.v3.ProcessingRequest>
          process(
              final io.grpc.stub.StreamObserver<
                      io.envoyproxy.envoy.service.ext_proc.v3.ProcessingResponse>
                  responseObserver) {
        ((io.grpc.stub.ServerCallStreamObserver<
                    io.envoyproxy.envoy.service.ext_proc.v3.ProcessingResponse>)
                responseObserver)
            .request(100);
        return new io.grpc.stub.StreamObserver<
            io.envoyproxy.envoy.service.ext_proc.v3.ProcessingRequest>() {
          @Override
          public void onNext(
              io.envoyproxy.envoy.service.ext_proc.v3.ProcessingRequest request) {
            if (request.hasRequestHeaders()) {
              responseObserver.onNext(
                  io.envoyproxy.envoy.service.ext_proc.v3.ProcessingResponse.newBuilder()
                      .setRequestHeaders(
                          io.envoyproxy.envoy.service.ext_proc.v3.HeadersResponse.newBuilder()
                              .build())
                      .build());
            } else if (request.hasResponseHeaders()) {
              capturedResponseHeadersRequest.set(request);
              // Sidecar mutates the trailers-only headers (which are the trailers)
              responseObserver.onNext(
                  io.envoyproxy.envoy.service.ext_proc.v3.ProcessingResponse.newBuilder()
                      .setResponseHeaders(
                          io.envoyproxy.envoy.service.ext_proc.v3.HeadersResponse.newBuilder()
                              .setResponse(
                                  io.envoyproxy.envoy.service.ext_proc.v3.CommonResponse
                                      .newBuilder()
                                      .setHeaderMutation(
                                          io.envoyproxy.envoy.service.ext_proc.v3.HeaderMutation
                                              .newBuilder()
                                              .addSetHeaders(
                                                  io.envoyproxy.envoy.config.core.v3
                                                      .HeaderValueOption.newBuilder()
                                                      .setHeader(
                                                          io.envoyproxy.envoy.config.core.v3
                                                              .HeaderValue.newBuilder()
                                                              .setKey("x-mutated-trailer")
                                                              .setValue("val")
                                                              .build())
                                                      .build())
                                              .build())
                                      .build())
                              .build())
                      .build());
              sidecarLatch.countDown();
              responseObserver.onCompleted();
            }
          }

          @Override
          public void onError(Throwable t) {
          }

          @Override
          public void onCompleted() {
          }
        };
      }
    }

    io.envoyproxy.envoy.service.ext_proc.v3.ExternalProcessorGrpc.ExternalProcessorImplBase
        extProcImpl = new MyExtProcImpl();
    grpcCleanup.register(InProcessServerBuilder.forName(myExtProcServerName)
        .addService(extProcImpl)
        .executor(Executors.newSingleThreadExecutor())
        .build().start());

    // Explicitly enable response headers for this test
    io.envoyproxy.envoy.extensions.filters.http.ext_proc.v3.ExternalProcessor proto =
        createBaseProto(myExtProcServerName)
            .setProcessingMode(
                io.envoyproxy.envoy.extensions.filters.http.ext_proc.v3.ProcessingMode.newBuilder()
                    .setResponseHeaderMode(
                        io.envoyproxy.envoy.extensions.filters.http.ext_proc.v3.ProcessingMode
                            .HeaderSendMode.SEND)
                    .build())
            .build();
    ExternalProcessorFilterConfig filterConfig =
        provider.parseFilterConfig(Any.pack(proto), filterContext).config;

    CachedChannelManager channelManager = new CachedChannelManager(config -> {
      return grpcCleanup.register(InProcessChannelBuilder.forName(myExtProcServerName)
          .executor(Executors.newSingleThreadExecutor())
          .build());
    });
    ExternalProcessorClientInterceptor interceptor = new ExternalProcessorClientInterceptor(
        filterConfig, channelManager, scheduler, FAKE_CONTEXT);

    // Data plane server returns trailers-only (onError results in trailers-only)
    dataPlaneServiceRegistry.addService(ServerServiceDefinition.builder("test.TestService")
        .addMethod(METHOD_SAY_HELLO, ServerCalls.asyncUnaryCall((request, responseObserver) -> {
          responseObserver.onError(
              Status.UNAUTHENTICATED
                  .withDescription("force-trailers-only")
                  .asRuntimeException());
        })).build());

    ManagedChannel dataPlaneChannel =
        grpcCleanup.register(
            InProcessChannelBuilder.forName(dataPlaneServerName)
                .executor(Executors.newSingleThreadExecutor())
                .build());

    final AtomicReference<Metadata> capturedAppTrailers = new AtomicReference<>();
    final CountDownLatch callLatch = new CountDownLatch(1);
    ClientCall<String, String> proxyCall =
        interceptCall(interceptor, 
            METHOD_SAY_HELLO,
            DEFAULT_CALL_OPTIONS.withExecutor(Executors.newSingleThreadExecutor()),
            dataPlaneChannel);
    proxyCall.start(new ClientCall.Listener<String>() {
      @Override 
      public void onClose(Status status, Metadata trailers) { 
        capturedAppTrailers.set(trailers);
        callLatch.countDown(); 
      }
    }, new Metadata());

    proxyCall.request(1);
    proxyCall.sendMessage("test");
    proxyCall.halfClose();

    assertThat(sidecarLatch.await(10, TimeUnit.SECONDS)).isTrue();
    assertThat(callLatch.await(10, TimeUnit.SECONDS)).isTrue();
    
    ProcessingRequest req = capturedResponseHeadersRequest.get();
    assertThat(req.hasResponseHeaders()).isTrue();
    assertThat(req.getResponseHeaders().getEndOfStream()).isTrue();
    
    Metadata appTrailers = capturedAppTrailers.get();
    assertThat(
            appTrailers.get(
                Metadata.Key.of("x-mutated-trailer", Metadata.ASCII_STRING_MARSHALLER)))
        .isEqualTo("val");
    
    channelManager.close();
  }

  @Test
  public void
      givenResponseHeaderModeDefault_whenTrailersOnlyReceived_thenResponseHeadersSentToExtProc()
      throws Exception {
    String myExtProcServerName = InProcessServerBuilder.generateName();
    final AtomicReference<io.envoyproxy.envoy.service.ext_proc.v3.ProcessingRequest>
        capturedResponseHeadersRequest = new AtomicReference<>();
    final CountDownLatch sidecarLatch = new CountDownLatch(1);

    class MyExtProcImpl extends io.envoyproxy.envoy.service.ext_proc.v3.ExternalProcessorGrpc
        .ExternalProcessorImplBase {
      @Override
      public io.grpc.stub.StreamObserver<
              io.envoyproxy.envoy.service.ext_proc.v3.ProcessingRequest>
          process(
              final io.grpc.stub.StreamObserver<
                      io.envoyproxy.envoy.service.ext_proc.v3.ProcessingResponse>
                  responseObserver) {
        ((io.grpc.stub.ServerCallStreamObserver<
                    io.envoyproxy.envoy.service.ext_proc.v3.ProcessingResponse>)
                responseObserver)
            .request(100);
        return new io.grpc.stub.StreamObserver<
            io.envoyproxy.envoy.service.ext_proc.v3.ProcessingRequest>() {
          @Override
          public void onNext(
              io.envoyproxy.envoy.service.ext_proc.v3.ProcessingRequest request) {
            if (request.hasRequestHeaders()) {
              responseObserver.onNext(
                  io.envoyproxy.envoy.service.ext_proc.v3.ProcessingResponse.newBuilder()
                      .setRequestHeaders(
                          io.envoyproxy.envoy.service.ext_proc.v3.HeadersResponse.newBuilder()
                              .build())
                      .build());
            } else if (request.hasResponseHeaders()) {
              capturedResponseHeadersRequest.set(request);
              // Sidecar mutates the trailers-only headers (which are the trailers)
              responseObserver.onNext(
                  io.envoyproxy.envoy.service.ext_proc.v3.ProcessingResponse.newBuilder()
                      .setResponseHeaders(
                          io.envoyproxy.envoy.service.ext_proc.v3.HeadersResponse.newBuilder()
                              .setResponse(
                                  io.envoyproxy.envoy.service.ext_proc.v3.CommonResponse
                                      .newBuilder()
                                      .setHeaderMutation(
                                          io.envoyproxy.envoy.service.ext_proc.v3.HeaderMutation
                                              .newBuilder()
                                              .addSetHeaders(
                                                  io.envoyproxy.envoy.config.core.v3
                                                      .HeaderValueOption.newBuilder()
                                                      .setHeader(
                                                          io.envoyproxy.envoy.config.core.v3
                                                              .HeaderValue.newBuilder()
                                                              .setKey("x-mutated-trailer")
                                                              .setValue("val")
                                                              .build())
                                                      .build())
                                              .build())
                                      .build())
                              .build())
                      .build());
              sidecarLatch.countDown();
              responseObserver.onCompleted();
            }
          }

          @Override
          public void onError(Throwable t) {
          }

          @Override
          public void onCompleted() {
          }
        };
      }
    }

    io.envoyproxy.envoy.service.ext_proc.v3.ExternalProcessorGrpc.ExternalProcessorImplBase
        extProcImpl = new MyExtProcImpl();
    grpcCleanup.register(InProcessServerBuilder.forName(myExtProcServerName)
        .addService(extProcImpl)
        .executor(Executors.newSingleThreadExecutor())
        .build().start());

    // Explicitly set response header mode to DEFAULT
    io.envoyproxy.envoy.extensions.filters.http.ext_proc.v3.ExternalProcessor proto =
        createBaseProto(myExtProcServerName)
            .setProcessingMode(
                io.envoyproxy.envoy.extensions.filters.http.ext_proc.v3.ProcessingMode.newBuilder()
                    .setResponseHeaderMode(
                        io.envoyproxy.envoy.extensions.filters.http.ext_proc.v3.ProcessingMode
                            .HeaderSendMode.DEFAULT)
                    .build())
            .build();
    ExternalProcessorFilterConfig filterConfig =
        provider.parseFilterConfig(Any.pack(proto), filterContext).config;

    CachedChannelManager channelManager = new CachedChannelManager(config -> {
      return grpcCleanup.register(InProcessChannelBuilder.forName(myExtProcServerName)
          .executor(Executors.newSingleThreadExecutor())
          .build());
    });
    ExternalProcessorClientInterceptor interceptor = new ExternalProcessorClientInterceptor(
        filterConfig, channelManager, scheduler, FAKE_CONTEXT);

    // Data plane server returns trailers-only (onError results in trailers-only)
    dataPlaneServiceRegistry.addService(ServerServiceDefinition.builder("test.TestService")
        .addMethod(METHOD_SAY_HELLO, ServerCalls.asyncUnaryCall((request, responseObserver) -> {
          responseObserver.onError(
              Status.UNAUTHENTICATED
                  .withDescription("force-trailers-only")
                  .asRuntimeException());
        })).build());

    ManagedChannel dataPlaneChannel =
        grpcCleanup.register(
            InProcessChannelBuilder.forName(dataPlaneServerName)
                .executor(Executors.newSingleThreadExecutor())
                .build());

    final AtomicReference<Metadata> capturedAppTrailers = new AtomicReference<>();
    final CountDownLatch callLatch = new CountDownLatch(1);
    ClientCall<String, String> proxyCall =
        interceptCall(interceptor, 
            METHOD_SAY_HELLO,
            DEFAULT_CALL_OPTIONS.withExecutor(Executors.newSingleThreadExecutor()),
            dataPlaneChannel);
    proxyCall.start(new ClientCall.Listener<String>() {
      @Override 
      public void onClose(Status status, Metadata trailers) { 
        capturedAppTrailers.set(trailers);
        callLatch.countDown(); 
      }
    }, new Metadata());

    proxyCall.request(1);
    proxyCall.sendMessage("test");
    proxyCall.halfClose();

    assertThat(sidecarLatch.await(10, TimeUnit.SECONDS)).isTrue();
    assertThat(callLatch.await(10, TimeUnit.SECONDS)).isTrue();
    
    ProcessingRequest req = capturedResponseHeadersRequest.get();
    assertThat(req.hasResponseHeaders()).isTrue();
    assertThat(req.getResponseHeaders().getEndOfStream()).isTrue();
    
    Metadata appTrailers = capturedAppTrailers.get();
    assertThat(
            appTrailers.get(
                Metadata.Key.of("x-mutated-trailer", Metadata.ASCII_STRING_MARSHALLER)))
        .isEqualTo("val");
    
    channelManager.close();
  }

  @Test
  public void
      givenResponseHeaderModeSkip_whenTrailersOnlyReceived_thenResponseHeadersNotSentToExtProc()
      throws Exception {
    String uniqueExtProcServerName = InProcessServerBuilder.generateName();
    String uniqueDataPlaneServerName = InProcessServerBuilder.generateName();

    final AtomicInteger sidecarTrailerCount = new AtomicInteger(0);
    final CountDownLatch sidecarLatch = new CountDownLatch(1);
    final CountDownLatch extProcCompletedLatch = new CountDownLatch(1);

    ExternalProcessorGrpc.ExternalProcessorImplBase extProcImpl;
    extProcImpl = new ExternalProcessorGrpc.ExternalProcessorImplBase() {
      @Override
      public StreamObserver<ProcessingRequest> process(
          final StreamObserver<ProcessingResponse> responseObserver) {
        ((ServerCallStreamObserver<ProcessingResponse>) responseObserver).request(100);
        return new StreamObserver<ProcessingRequest>() {
          @Override
          public void onNext(ProcessingRequest request) {
            if (request.hasResponseTrailers()) {
              sidecarTrailerCount.incrementAndGet();
            } else if (request.hasResponseHeaders()) {
              sidecarTrailerCount.incrementAndGet();
            } else if (request.hasRequestHeaders()) {
              responseObserver.onNext(ProcessingResponse.newBuilder()
                  .setRequestHeaders(HeadersResponse.newBuilder().build())
                  .build());
              sidecarLatch.countDown();
            }
          }

          @Override
          public void onError(Throwable t) {}

          @Override
          public void onCompleted() {
            responseObserver.onCompleted();
            extProcCompletedLatch.countDown();
          }
        };
      }
    };
    grpcCleanup.register(InProcessServerBuilder.forName(uniqueExtProcServerName)
        .addService(extProcImpl)
        .executor(Executors.newSingleThreadExecutor())
        .build()
        .start());

    // SKIP mode for headers
    ExternalProcessor proto = createBaseProto(uniqueExtProcServerName)
        .setProcessingMode(ProcessingMode.newBuilder()
            .setResponseHeaderMode(ProcessingMode.HeaderSendMode.SKIP)
            .build())
        .build();
    ExternalProcessorFilterConfig filterConfig =
        provider.parseFilterConfig(Any.pack(proto), filterContext).config;

    CachedChannelManager channelManager = new CachedChannelManager(config -> {
      return grpcCleanup.register(
          InProcessChannelBuilder.forName(uniqueExtProcServerName)
              .executor(Executors.newSingleThreadExecutor())
              .build());
    });
    ExternalProcessorClientInterceptor interceptor = new ExternalProcessorClientInterceptor(
        filterConfig, channelManager, scheduler, FAKE_CONTEXT);

    MutableHandlerRegistry uniqueDataPlaneRegistry = new MutableHandlerRegistry();
    uniqueDataPlaneRegistry.addService(ServerServiceDefinition.builder("test.TestService")
        .addMethod(METHOD_SAY_HELLO, ServerCalls.asyncUnaryCall((request, responseObserver) -> {
          Metadata trailers = new Metadata();
          trailers.put(
              Metadata.Key.of("x-dataplane-trailer", Metadata.ASCII_STRING_MARSHALLER),
              "original");
          responseObserver.onError(
              Status.INVALID_ARGUMENT
                  .withDescription("Custom DataPlane Error")
                  .asRuntimeException(trailers));
        })).build());
    
    grpcCleanup.register(InProcessServerBuilder.forName(uniqueDataPlaneServerName)
        .fallbackHandlerRegistry(uniqueDataPlaneRegistry)
        .executor(Executors.newSingleThreadExecutor())
        .build().start());
         
    ManagedChannel dataPlaneChannel =
        grpcCleanup.register(
            InProcessChannelBuilder.forName(uniqueDataPlaneServerName)
                .executor(Executors.newSingleThreadExecutor())
                .build());

    final CountDownLatch appCloseLatch = new CountDownLatch(1);
    final AtomicReference<Status> capturedStatus = new AtomicReference<>();
    final AtomicReference<Metadata> capturedTrailers = new AtomicReference<>();

    ClientCall<String, String> proxyCall =
        interceptCall(interceptor, 
            METHOD_SAY_HELLO,
            DEFAULT_CALL_OPTIONS.withExecutor(MoreExecutors.directExecutor()),
            dataPlaneChannel);
    proxyCall.start(new ClientCall.Listener<String>() {
      @Override
      public void onClose(Status status, Metadata trailers) {
        capturedStatus.set(status);
        capturedTrailers.set(trailers);
        appCloseLatch.countDown();
      }
    }, new Metadata());
    proxyCall.request(1);
    proxyCall.sendMessage("test");
    proxyCall.halfClose();

    assertThat(sidecarLatch.await(10, TimeUnit.SECONDS)).isTrue();
    assertThat(appCloseLatch.await(10, TimeUnit.SECONDS)).isTrue();
    // Wait for the ext_proc stream to complete
    assertThat(extProcCompletedLatch.await(5, TimeUnit.SECONDS)).isTrue();
    assertThat(sidecarTrailerCount.get()).isEqualTo(0);

    // Verify status was propagated correctly
    assertThat(capturedStatus.get().getCode()).isEqualTo(Status.Code.INVALID_ARGUMENT);
    assertThat(capturedStatus.get().getDescription()).isEqualTo("Custom DataPlane Error");

    // Verify trailers contain dataplane trailer
    Metadata finalTrailers = capturedTrailers.get();
    assertThat(finalTrailers.get(
        Metadata.Key.of("x-dataplane-trailer", Metadata.ASCII_STRING_MARSHALLER)))
        .isEqualTo("original");
    
    channelManager.close();
  }



  // --- Category 12: Half-Close handling ---

  @Test
  @SuppressWarnings("unchecked")
  public void givenRequestBodyModeGrpc_whenHalfCloseCalled_thenSuperHalfCloseDeferred()
      throws Exception {
    ExternalProcessor proto = ExternalProcessor.newBuilder()
        .setGrpcService(GrpcService.newBuilder()
            .setGoogleGrpc(GrpcService.GoogleGrpc.newBuilder()
                .setTargetUri("in-process:///" + extProcServerName)
                .addChannelCredentialsPlugin(Any.newBuilder()
                    .setTypeUrl("type.googleapis.com/envoy.extensions.grpc_service." 
                + "channel_credentials.insecure.v3.InsecureCredentials")
                    .build())
                .build())
            .build())
        .setProcessingMode(ProcessingMode.newBuilder()
            .setRequestHeaderMode(ProcessingMode.HeaderSendMode.SKIP)
            .setRequestBodyMode(ProcessingMode.BodySendMode.GRPC).build())
        .build();
    ConfigOrError<ExternalProcessorFilterConfig> configOrError =
        provider.parseFilterConfig(Any.pack(proto), filterContext);
    assertThat(configOrError.errorDetail).isNull();
    ExternalProcessorFilterConfig filterConfig = configOrError.config;

    // External Processor Server
    final CountDownLatch halfCloseLatch = new CountDownLatch(1);
    ExternalProcessorGrpc.ExternalProcessorImplBase extProcImpl;
    extProcImpl = new ExternalProcessorGrpc.ExternalProcessorImplBase() {
      @Override
      @SuppressWarnings("unchecked")
      public StreamObserver<ProcessingRequest> process(
          StreamObserver<ProcessingResponse> responseObserver) {
        ((ServerCallStreamObserver<ProcessingResponse>) responseObserver).request(100);
        return new StreamObserver<ProcessingRequest>() {
          @Override
          public void onNext(ProcessingRequest request) {
            if (request.hasRequestBody()
                && request.getRequestBody().getEndOfStreamWithoutMessage()) {
              halfCloseLatch.countDown();
            }
          }

          @Override
          public void onError(Throwable t) {
          }

          @Override
          public void onCompleted() {
          }
        };
      }
    };
    grpcCleanup.register(InProcessServerBuilder.forName(extProcServerName)
        .addService(extProcImpl)
        .directExecutor()
        .build().start());

    CachedChannelManager channelManager = new CachedChannelManager(config -> {
      return grpcCleanup.register(
          InProcessChannelBuilder.forName(extProcServerName).directExecutor().build());
    });

    ExternalProcessorClientInterceptor interceptor = new ExternalProcessorClientInterceptor(
        filterConfig, channelManager, scheduler, FAKE_CONTEXT);

    final CountDownLatch dataPlaneHalfCloseLatch = new CountDownLatch(1);
    dataPlaneServiceRegistry.addService(ServerServiceDefinition.builder("test.TestService")
        .addMethod(METHOD_SAY_HELLO, ServerCalls.asyncUnaryCall(
            (request, responseObserver) -> {
              // Should only be called AFTER sidecar response
              dataPlaneHalfCloseLatch.countDown();
              responseObserver.onNext("Hello");
              responseObserver.onCompleted();
            }))
        .build());

    ManagedChannel dataPlaneChannel = grpcCleanup.register(
        InProcessChannelBuilder.forName(dataPlaneServerName).directExecutor().build());

    CallOptions callOptions = DEFAULT_CALL_OPTIONS.withExecutor(MoreExecutors.directExecutor());
    ClientCall<String, String> proxyCall =
        interceptCall(interceptor, METHOD_SAY_HELLO, callOptions, dataPlaneChannel);
    proxyCall.start(new ClientCall.Listener<String>() {}, new Metadata());

    proxyCall.halfClose();

    // Verify sidecar received end_of_stream_without_message
    assertThat(halfCloseLatch.await(5, TimeUnit.SECONDS)).isTrue();
    
    // Verify main call NOT yet started (data plane server NOT yet reached)
    assertThat(dataPlaneHalfCloseLatch.getCount()).isEqualTo(1);
    
    proxyCall.cancel("Cleanup", null);
    channelManager.close();
  }

  @Test
  @SuppressWarnings("unchecked")
  public void deferredHalfClose_whenExtProcRespondsWithEosWithoutMessage_thenSuperHalfCloseCalled()
      throws Exception {
    String uniqueExtProcServerName = InProcessServerBuilder.generateName();
    String uniqueDataPlaneServerName = InProcessServerBuilder.generateName();
    ExternalProcessor proto = ExternalProcessor.newBuilder()
        .setGrpcService(GrpcService.newBuilder()
            .setGoogleGrpc(GrpcService.GoogleGrpc.newBuilder()
                .setTargetUri("in-process:///" + uniqueExtProcServerName)
                .addChannelCredentialsPlugin(Any.newBuilder()
                    .setTypeUrl("type.googleapis.com/envoy.extensions.grpc_service." 
                + "channel_credentials.insecure.v3.InsecureCredentials")
                    .build())
                .build())
            .build())
        .setProcessingMode(ProcessingMode.newBuilder()
            .setRequestHeaderMode(ProcessingMode.HeaderSendMode.SKIP)
            .setRequestBodyMode(ProcessingMode.BodySendMode.GRPC).build())
        .build();
    ConfigOrError<ExternalProcessorFilterConfig> configOrError =
        provider.parseFilterConfig(Any.pack(proto), filterContext);
    assertThat(configOrError.errorDetail).isNull();
    ExternalProcessorFilterConfig filterConfig = configOrError.config;

    // External Processor Server
    ExternalProcessorGrpc.ExternalProcessorImplBase extProcImpl;
    extProcImpl = new ExternalProcessorGrpc.ExternalProcessorImplBase() {
      @Override
      @SuppressWarnings("unchecked")
      public StreamObserver<ProcessingRequest> process(
          final StreamObserver<ProcessingResponse> responseObserver) {
        ((ServerCallStreamObserver<ProcessingResponse>) responseObserver).request(100);
        return new StreamObserver<ProcessingRequest>() {
          @Override
          public void onNext(ProcessingRequest request) {
            if (request.hasRequestBody()) {
              if (request.getRequestBody().getEndOfStreamWithoutMessage()) {
                responseObserver.onNext(ProcessingResponse.newBuilder()
                    .setRequestBody(BodyResponse.newBuilder()
                        .setResponse(CommonResponse.newBuilder()
                            .setBodyMutation(BodyMutation.newBuilder()
                                .setStreamedResponse(StreamedBodyResponse.newBuilder()
                                    .setBody(ByteString.copyFromUtf8("mutated1"))
                                    .build())
                                .build())
                            .build())
                        .build())
                    .build());
                responseObserver.onNext(ProcessingResponse.newBuilder()
                    .setRequestBody(BodyResponse.newBuilder()
                        .setResponse(CommonResponse.newBuilder()
                            .setBodyMutation(BodyMutation.newBuilder()
                                .setStreamedResponse(StreamedBodyResponse.newBuilder()
                                    .setBody(ByteString.copyFromUtf8("mutated2"))
                                    .build())
                                .build())
                            .build())
                        .build())
                    .build());
                responseObserver.onNext(ProcessingResponse.newBuilder()
                    .setRequestBody(BodyResponse.newBuilder()
                        .setResponse(CommonResponse.newBuilder()
                            .setBodyMutation(BodyMutation.newBuilder()
                                .setStreamedResponse(StreamedBodyResponse.newBuilder()
                                    .setEndOfStreamWithoutMessage(true)
                                    .build())
                                .build())
                            .build())
                        .build())
                    .build());
              }
            }
          }

          @Override
          public void onError(Throwable t) {
          }

          @Override
          public void onCompleted() {
            responseObserver.onCompleted();
          }
        };
      }
    };
    grpcCleanup.register(InProcessServerBuilder.forName(uniqueExtProcServerName)
        .addService(extProcImpl)
        .directExecutor()
        .build().start());

    CachedChannelManager channelManager = new CachedChannelManager(config -> {
      return grpcCleanup.register(
          InProcessChannelBuilder.forName(uniqueExtProcServerName).directExecutor().build());
    });

    ExternalProcessorClientInterceptor interceptor = new ExternalProcessorClientInterceptor(
        filterConfig, channelManager, scheduler, FAKE_CONTEXT);

    final List<String> serverReceivedMessages = new java.util.concurrent.CopyOnWriteArrayList<>();
    MutableHandlerRegistry uniqueRegistry = new MutableHandlerRegistry();
    grpcCleanup.register(InProcessServerBuilder.forName(uniqueDataPlaneServerName)
        .fallbackHandlerRegistry(uniqueRegistry)
        .directExecutor()
        .build().start());
    uniqueRegistry.addService(ServerServiceDefinition.builder("test.TestService")
        .addMethod(METHOD_CLIENT_STREAMING, ServerCalls.asyncClientStreamingCall(
            new ServerCalls.ClientStreamingMethod<String, String>() {
              @Override
              public StreamObserver<String> invoke(StreamObserver<String> responseObserver) {
                return new StreamObserver<String>() {
                  @Override
                  public void onNext(String value) {
                    serverReceivedMessages.add(value);
                  }

                  @Override
                  public void onError(Throwable t) {
                  }

                  @Override
                  public void onCompleted() {
                    responseObserver.onNext("Ack");
                    responseObserver.onCompleted();
                  }
                };
              }
            }))
        .build());

    final java.util.concurrent.CountDownLatch dataPlaneHalfClosedLatch =
        new java.util.concurrent.CountDownLatch(1);
    ManagedChannel dataPlaneChannel = grpcCleanup.register(
        InProcessChannelBuilder.forName(uniqueDataPlaneServerName)
            .intercept(new ClientInterceptor() {
              @Override
              public <ReqT, RespT> ClientCall<ReqT, RespT> interceptCall(
                  MethodDescriptor<ReqT, RespT> method, CallOptions callOptions, Channel next) {
                return new io.grpc.ForwardingClientCall.SimpleForwardingClientCall<ReqT, RespT>(
                    next.newCall(method, callOptions)) {
                  @Override
                  public void halfClose() {
                    dataPlaneHalfClosedLatch.countDown();
                    super.halfClose();
                  }
                };
              }
            })
            .directExecutor()
            .build());

    CallOptions callOptions = DEFAULT_CALL_OPTIONS.withExecutor(MoreExecutors.directExecutor());
    ClientCall<String, String> proxyCall =
        interceptCall(interceptor, METHOD_CLIENT_STREAMING, callOptions, dataPlaneChannel);
    proxyCall.start(new ClientCall.Listener<String>() {}, new Metadata());

    proxyCall.request(1);
    proxyCall.halfClose();

    assertThat(dataPlaneHalfClosedLatch.await(5, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
    assertThat(serverReceivedMessages).containsExactly("mutated1", "mutated2");

    proxyCall.cancel("Cleanup", null);
    channelManager.close();
  }

  @Test
  @SuppressWarnings("unchecked")
  public void givenDeferredHalfClose_whenExtProcRespondsWithEndOfStream_thenSuperHalfCloseCalled()
      throws Exception {
    String uniqueExtProcServerName = InProcessServerBuilder.generateName();
    String uniqueDataPlaneServerName = InProcessServerBuilder.generateName();
    ExternalProcessor proto = ExternalProcessor.newBuilder()
        .setGrpcService(GrpcService.newBuilder()
            .setGoogleGrpc(GrpcService.GoogleGrpc.newBuilder()
                .setTargetUri("in-process:///" + uniqueExtProcServerName)
                .addChannelCredentialsPlugin(Any.newBuilder()
                    .setTypeUrl("type.googleapis.com/envoy.extensions.grpc_service." 
                + "channel_credentials.insecure.v3.InsecureCredentials")
                    .build())
                .build())
            .build())
        .setProcessingMode(ProcessingMode.newBuilder()
            .setRequestHeaderMode(ProcessingMode.HeaderSendMode.SKIP)
            .setRequestBodyMode(ProcessingMode.BodySendMode.GRPC).build())
        .build();
    ConfigOrError<ExternalProcessorFilterConfig> configOrError =
        provider.parseFilterConfig(Any.pack(proto), filterContext);
    assertThat(configOrError.errorDetail).isNull();
    ExternalProcessorFilterConfig filterConfig = configOrError.config;

    // External Processor Server
    ExternalProcessorGrpc.ExternalProcessorImplBase extProcImpl;
    extProcImpl = new ExternalProcessorGrpc.ExternalProcessorImplBase() {
      @Override
      @SuppressWarnings("unchecked")
      public StreamObserver<ProcessingRequest> process(
          final StreamObserver<ProcessingResponse> responseObserver) {
        ((ServerCallStreamObserver<ProcessingResponse>) responseObserver).request(100);
        return new StreamObserver<ProcessingRequest>() {
          @Override
          public void onNext(ProcessingRequest request) {
            if (request.hasRequestBody()) {
              if (request.getRequestBody().getEndOfStreamWithoutMessage()) {
                responseObserver.onNext(ProcessingResponse.newBuilder()
                    .setRequestBody(BodyResponse.newBuilder()
                        .setResponse(CommonResponse.newBuilder()
                            .setBodyMutation(BodyMutation.newBuilder()
                                .setStreamedResponse(StreamedBodyResponse.newBuilder()
                                    .setBody(ByteString.copyFromUtf8("mutated1"))
                                    .build())
                                .build())
                            .build())
                        .build())
                    .build());
                responseObserver.onNext(ProcessingResponse.newBuilder()
                    .setRequestBody(BodyResponse.newBuilder()
                        .setResponse(CommonResponse.newBuilder()
                            .setBodyMutation(BodyMutation.newBuilder()
                                .setStreamedResponse(StreamedBodyResponse.newBuilder()
                                    .setBody(ByteString.copyFromUtf8("mutated2"))
                                    .setEndOfStream(true)
                                    .build())
                                .build())
                            .build())
                        .build())
                    .build());
              }
            }
          }

          @Override
          public void onError(Throwable t) {
          }

          @Override
          public void onCompleted() {
            responseObserver.onCompleted();
          }
        };
      }
    };
    grpcCleanup.register(InProcessServerBuilder.forName(uniqueExtProcServerName)
        .addService(extProcImpl)
        .directExecutor()
        .build().start());

    CachedChannelManager channelManager = new CachedChannelManager(config -> {
      return grpcCleanup.register(
          InProcessChannelBuilder.forName(uniqueExtProcServerName).directExecutor().build());
    });

    ExternalProcessorClientInterceptor interceptor = new ExternalProcessorClientInterceptor(
        filterConfig, channelManager, scheduler, FAKE_CONTEXT);

    final List<String> serverReceivedMessages = new java.util.concurrent.CopyOnWriteArrayList<>();
    MutableHandlerRegistry uniqueRegistry = new MutableHandlerRegistry();
    grpcCleanup.register(InProcessServerBuilder.forName(uniqueDataPlaneServerName)
        .fallbackHandlerRegistry(uniqueRegistry)
        .directExecutor()
        .build().start());
    uniqueRegistry.addService(ServerServiceDefinition.builder("test.TestService")
        .addMethod(METHOD_CLIENT_STREAMING, ServerCalls.asyncClientStreamingCall(
            new ServerCalls.ClientStreamingMethod<String, String>() {
              @Override
              public StreamObserver<String> invoke(StreamObserver<String> responseObserver) {
                return new StreamObserver<String>() {
                  @Override
                  public void onNext(String value) {
                    serverReceivedMessages.add(value);
                  }

                  @Override
                  public void onError(Throwable t) {
                  }

                  @Override
                  public void onCompleted() {
                    responseObserver.onNext("Ack");
                    responseObserver.onCompleted();
                  }
                };
              }
            }))
        .build());

    final java.util.concurrent.CountDownLatch dataPlaneHalfClosedLatch =
        new java.util.concurrent.CountDownLatch(1);
    ManagedChannel dataPlaneChannel = grpcCleanup.register(
        InProcessChannelBuilder.forName(uniqueDataPlaneServerName)
            .intercept(new ClientInterceptor() {
              @Override
              public <ReqT, RespT> ClientCall<ReqT, RespT> interceptCall(
                  MethodDescriptor<ReqT, RespT> method, CallOptions callOptions, Channel next) {
                return new io.grpc.ForwardingClientCall.SimpleForwardingClientCall<ReqT, RespT>(
                    next.newCall(method, callOptions)) {
                  @Override
                  public void halfClose() {
                    dataPlaneHalfClosedLatch.countDown();
                    super.halfClose();
                  }
                };
              }
            })
            .directExecutor()
            .build());

    CallOptions callOptions = DEFAULT_CALL_OPTIONS.withExecutor(MoreExecutors.directExecutor());
    ClientCall<String, String> proxyCall =
        interceptCall(interceptor, METHOD_CLIENT_STREAMING, callOptions, dataPlaneChannel);
    proxyCall.start(new ClientCall.Listener<String>() {}, new Metadata());

    proxyCall.request(1);
    proxyCall.halfClose();

    assertThat(dataPlaneHalfClosedLatch.await(5, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
    assertThat(serverReceivedMessages).containsExactly("mutated1", "mutated2");

    proxyCall.cancel("Cleanup", null);
    channelManager.close();
  }

  @Test
  @SuppressWarnings("unchecked")
  public void
      extProcRespondsWithEosWithoutMsg_whenAppNotHalfClosed_thenSuperHalfClose_moreDiscarded()
      throws Exception {
    String uniqueExtProcServerName = InProcessServerBuilder.generateName();
    String uniqueDataPlaneServerName = InProcessServerBuilder.generateName();
    ExternalProcessor proto = ExternalProcessor.newBuilder()
        .setGrpcService(GrpcService.newBuilder()
            .setGoogleGrpc(GrpcService.GoogleGrpc.newBuilder()
                .setTargetUri("in-process:///" + uniqueExtProcServerName)
                .addChannelCredentialsPlugin(Any.newBuilder()
                    .setTypeUrl("type.googleapis.com/envoy.extensions.grpc_service." 
                + "channel_credentials.insecure.v3.InsecureCredentials")
                    .build())
                .build())
            .build())
        .setProcessingMode(ProcessingMode.newBuilder()
            .setRequestHeaderMode(ProcessingMode.HeaderSendMode.SKIP)
            .setRequestBodyMode(ProcessingMode.BodySendMode.GRPC).build())
        .build();
    ConfigOrError<ExternalProcessorFilterConfig> configOrError =
        provider.parseFilterConfig(Any.pack(proto), filterContext);
    assertThat(configOrError.errorDetail).isNull();
    ExternalProcessorFilterConfig filterConfig = configOrError.config;

    final List<ProcessingRequest> extProcRequests =
        new java.util.concurrent.CopyOnWriteArrayList<>();
    // External Processor Server
    ExternalProcessorGrpc.ExternalProcessorImplBase extProcImpl;
    extProcImpl = new ExternalProcessorGrpc.ExternalProcessorImplBase() {
      @Override
      @SuppressWarnings("unchecked")
      public StreamObserver<ProcessingRequest> process(
          final StreamObserver<ProcessingResponse> responseObserver) {
        ((ServerCallStreamObserver<ProcessingResponse>) responseObserver).request(100);
        return new StreamObserver<ProcessingRequest>() {
          @Override
          public void onNext(ProcessingRequest request) {
            extProcRequests.add(request);
            if (request.hasRequestBody()) {
              responseObserver.onNext(ProcessingResponse.newBuilder()
                  .setRequestBody(BodyResponse.newBuilder()
                      .setResponse(CommonResponse.newBuilder()
                          .setBodyMutation(BodyMutation.newBuilder()
                              .setStreamedResponse(StreamedBodyResponse.newBuilder()
                                  .setBody(ByteString.copyFromUtf8("mutated1"))
                                  .build())
                              .build())
                          .build())
                      .build())
                  .build());
              responseObserver.onNext(ProcessingResponse.newBuilder()
                  .setRequestBody(BodyResponse.newBuilder()
                      .setResponse(CommonResponse.newBuilder()
                          .setBodyMutation(BodyMutation.newBuilder()
                              .setStreamedResponse(StreamedBodyResponse.newBuilder()
                                  .setBody(ByteString.copyFromUtf8("mutated2"))
                                  .build())
                              .build())
                          .build())
                      .build())
                  .build());
              responseObserver.onNext(ProcessingResponse.newBuilder()
                  .setRequestBody(BodyResponse.newBuilder()
                      .setResponse(CommonResponse.newBuilder()
                          .setBodyMutation(BodyMutation.newBuilder()
                              .setStreamedResponse(StreamedBodyResponse.newBuilder()
                                  .setEndOfStreamWithoutMessage(true)
                                  .build())
                              .build())
                          .build())
                      .build())
                  .build());
            }
          }

          @Override
          public void onError(Throwable t) {
          }

          @Override
          public void onCompleted() {
            responseObserver.onCompleted();
          }
        };
      }
    };
    grpcCleanup.register(InProcessServerBuilder.forName(uniqueExtProcServerName)
        .addService(extProcImpl)
        .directExecutor()
        .build().start());

    CachedChannelManager channelManager = new CachedChannelManager(config -> {
      return grpcCleanup.register(
          InProcessChannelBuilder.forName(uniqueExtProcServerName).directExecutor().build());
    });

    ExternalProcessorClientInterceptor interceptor = new ExternalProcessorClientInterceptor(
        filterConfig, channelManager, scheduler, FAKE_CONTEXT);

    final List<String> serverReceivedMessages = new java.util.concurrent.CopyOnWriteArrayList<>();
    MutableHandlerRegistry uniqueRegistry = new MutableHandlerRegistry();
    grpcCleanup.register(InProcessServerBuilder.forName(uniqueDataPlaneServerName)
        .fallbackHandlerRegistry(uniqueRegistry)
        .directExecutor()
        .build().start());
    uniqueRegistry.addService(ServerServiceDefinition.builder("test.TestService")
        .addMethod(METHOD_CLIENT_STREAMING, ServerCalls.asyncClientStreamingCall(
            new ServerCalls.ClientStreamingMethod<String, String>() {
              @Override
              public StreamObserver<String> invoke(StreamObserver<String> responseObserver) {
                return new StreamObserver<String>() {
                  @Override
                  public void onNext(String value) {
                    serverReceivedMessages.add(value);
                  }

                  @Override
                  public void onError(Throwable t) {
                  }

                  @Override
                  public void onCompleted() {
                    responseObserver.onNext("Ack");
                    responseObserver.onCompleted();
                  }
                };
              }
            }))
        .build());

    final java.util.concurrent.CountDownLatch dataPlaneHalfClosedLatch =
        new java.util.concurrent.CountDownLatch(1);
    ManagedChannel dataPlaneChannel = grpcCleanup.register(
        InProcessChannelBuilder.forName(uniqueDataPlaneServerName)
            .intercept(new ClientInterceptor() {
              @Override
              public <ReqT, RespT> ClientCall<ReqT, RespT> interceptCall(
                  MethodDescriptor<ReqT, RespT> method, CallOptions callOptions, Channel next) {
                return new io.grpc.ForwardingClientCall.SimpleForwardingClientCall<ReqT, RespT>(
                    next.newCall(method, callOptions)) {
                  @Override
                  public void halfClose() {
                    dataPlaneHalfClosedLatch.countDown();
                    super.halfClose();
                  }
                };
              }
            })
            .directExecutor()
            .build());

    CallOptions callOptions = DEFAULT_CALL_OPTIONS.withExecutor(MoreExecutors.directExecutor());
    ClientCall<String, String> proxyCall =
        interceptCall(interceptor, METHOD_CLIENT_STREAMING, callOptions, dataPlaneChannel);
    proxyCall.start(new ClientCall.Listener<String>() {}, new Metadata());

    proxyCall.request(1);
    proxyCall.sendMessage("req1");

    assertThat(dataPlaneHalfClosedLatch.await(5, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
    assertThat(serverReceivedMessages).containsExactly("mutated1", "mutated2");

    // Client app continues to send messages after super half close propagated.
    proxyCall.sendMessage("req2");

    // Assert that these messages are discarded and not propagated to either
    // the ext_proc or the dataplane.
    assertThat(serverReceivedMessages).containsExactly("mutated1", "mutated2");

    List<HttpBody> requestBodies = new java.util.ArrayList<>();
    for (ProcessingRequest req : extProcRequests) {
      if (req.hasRequestBody()) {
        requestBodies.add(req.getRequestBody());
      }
    }
    assertThat(requestBodies).hasSize(1);
    assertThat(requestBodies.get(0).getBody().toStringUtf8()).isEqualTo("req1");

    proxyCall.cancel("Cleanup", null);
    channelManager.close();
  }

  @Test
  @SuppressWarnings("unchecked")
  public void
      givenExtProcRespondsWithEos_whenAppHasNotHalfClosed_thenSuperHalfClose_moreDiscarded()
      throws Exception {
    String uniqueExtProcServerName = InProcessServerBuilder.generateName();
    String uniqueDataPlaneServerName = InProcessServerBuilder.generateName();
    ExternalProcessor proto = ExternalProcessor.newBuilder()
        .setGrpcService(GrpcService.newBuilder()
            .setGoogleGrpc(GrpcService.GoogleGrpc.newBuilder()
                .setTargetUri("in-process:///" + uniqueExtProcServerName)
                .addChannelCredentialsPlugin(Any.newBuilder()
                    .setTypeUrl("type.googleapis.com/envoy.extensions.grpc_service." 
                + "channel_credentials.insecure.v3.InsecureCredentials")
                    .build())
                .build())
            .build())
        .setProcessingMode(ProcessingMode.newBuilder()
            .setRequestHeaderMode(ProcessingMode.HeaderSendMode.SKIP)
            .setRequestBodyMode(ProcessingMode.BodySendMode.GRPC).build())
        .build();
    ConfigOrError<ExternalProcessorFilterConfig> configOrError =
        provider.parseFilterConfig(Any.pack(proto), filterContext);
    assertThat(configOrError.errorDetail).isNull();
    ExternalProcessorFilterConfig filterConfig = configOrError.config;

    final List<ProcessingRequest> extProcRequests =
        new java.util.concurrent.CopyOnWriteArrayList<>();
    // External Processor Server
    ExternalProcessorGrpc.ExternalProcessorImplBase extProcImpl;
    extProcImpl = new ExternalProcessorGrpc.ExternalProcessorImplBase() {
      @Override
      @SuppressWarnings("unchecked")
      public StreamObserver<ProcessingRequest> process(
          final StreamObserver<ProcessingResponse> responseObserver) {
        ((ServerCallStreamObserver<ProcessingResponse>) responseObserver).request(100);
        return new StreamObserver<ProcessingRequest>() {
          @Override
          public void onNext(ProcessingRequest request) {
            extProcRequests.add(request);
            if (request.hasRequestBody()) {
              responseObserver.onNext(ProcessingResponse.newBuilder()
                  .setRequestBody(BodyResponse.newBuilder()
                      .setResponse(CommonResponse.newBuilder()
                          .setBodyMutation(BodyMutation.newBuilder()
                              .setStreamedResponse(StreamedBodyResponse.newBuilder()
                                  .setBody(ByteString.copyFromUtf8("mutated1"))
                                  .build())
                              .build())
                          .build())
                      .build())
                  .build());
              responseObserver.onNext(ProcessingResponse.newBuilder()
                  .setRequestBody(BodyResponse.newBuilder()
                      .setResponse(CommonResponse.newBuilder()
                          .setBodyMutation(BodyMutation.newBuilder()
                              .setStreamedResponse(StreamedBodyResponse.newBuilder()
                                  .setBody(ByteString.copyFromUtf8("mutated2"))
                                  .setEndOfStream(true)
                                  .build())
                              .build())
                          .build())
                      .build())
                  .build());
            }
          }

          @Override
          public void onError(Throwable t) {
          }

          @Override
          public void onCompleted() {
            responseObserver.onCompleted();
          }
        };
      }
    };
    grpcCleanup.register(InProcessServerBuilder.forName(uniqueExtProcServerName)
        .addService(extProcImpl)
        .directExecutor()
        .build().start());

    CachedChannelManager channelManager = new CachedChannelManager(config -> {
      return grpcCleanup.register(
          InProcessChannelBuilder.forName(uniqueExtProcServerName).directExecutor().build());
    });

    ExternalProcessorClientInterceptor interceptor = new ExternalProcessorClientInterceptor(
        filterConfig, channelManager, scheduler, FAKE_CONTEXT);

    final List<String> serverReceivedMessages = new java.util.concurrent.CopyOnWriteArrayList<>();
    MutableHandlerRegistry uniqueRegistry = new MutableHandlerRegistry();
    grpcCleanup.register(InProcessServerBuilder.forName(uniqueDataPlaneServerName)
        .fallbackHandlerRegistry(uniqueRegistry)
        .directExecutor()
        .build().start());
    uniqueRegistry.addService(ServerServiceDefinition.builder("test.TestService")
        .addMethod(METHOD_CLIENT_STREAMING, ServerCalls.asyncClientStreamingCall(
            new ServerCalls.ClientStreamingMethod<String, String>() {
              @Override
              public StreamObserver<String> invoke(StreamObserver<String> responseObserver) {
                return new StreamObserver<String>() {
                  @Override
                  public void onNext(String value) {
                    serverReceivedMessages.add(value);
                  }

                  @Override
                  public void onError(Throwable t) {
                  }

                  @Override
                  public void onCompleted() {
                    responseObserver.onNext("Ack");
                    responseObserver.onCompleted();
                  }
                };
              }
            }))
        .build());

    final java.util.concurrent.CountDownLatch dataPlaneHalfClosedLatch =
        new java.util.concurrent.CountDownLatch(1);
    ManagedChannel dataPlaneChannel = grpcCleanup.register(
        InProcessChannelBuilder.forName(uniqueDataPlaneServerName)
            .intercept(new ClientInterceptor() {
              @Override
              public <ReqT, RespT> ClientCall<ReqT, RespT> interceptCall(
                  MethodDescriptor<ReqT, RespT> method, CallOptions callOptions, Channel next) {
                return new io.grpc.ForwardingClientCall.SimpleForwardingClientCall<ReqT, RespT>(
                    next.newCall(method, callOptions)) {
                  @Override
                  public void halfClose() {
                    dataPlaneHalfClosedLatch.countDown();
                    super.halfClose();
                  }
                };
              }
            })
            .directExecutor()
            .build());

    CallOptions callOptions = DEFAULT_CALL_OPTIONS.withExecutor(MoreExecutors.directExecutor());
    ClientCall<String, String> proxyCall =
        interceptCall(interceptor, METHOD_CLIENT_STREAMING, callOptions, dataPlaneChannel);
    proxyCall.start(new ClientCall.Listener<String>() {}, new Metadata());

    proxyCall.request(1);
    proxyCall.sendMessage("req1");

    assertThat(dataPlaneHalfClosedLatch.await(5, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
    assertThat(serverReceivedMessages).containsExactly("mutated1", "mutated2");

    // Client app continues to send messages after super half close propagated.
    proxyCall.sendMessage("req2");

    // Assert that these messages are discarded and not propagated to either
    // the ext_proc or the dataplane.
    assertThat(serverReceivedMessages).containsExactly("mutated1", "mutated2");

    List<HttpBody> requestBodies = new java.util.ArrayList<>();
    for (ProcessingRequest req : extProcRequests) {
      if (req.hasRequestBody()) {
        requestBodies.add(req.getRequestBody());
      }
    }
    assertThat(requestBodies).hasSize(1);
    assertThat(requestBodies.get(0).getBody().toStringUtf8()).isEqualTo("req1");

    proxyCall.cancel("Cleanup", null);
    channelManager.close();
  }



  // --- Category 13: Outbound Backpressure (isReady / onReady) ---

  @Test
  @SuppressWarnings("unchecked")
  public void givenObservabilityTrue_whenExtProcBusy_thenIsReadyReturnsFalse()
      throws Exception {
    String uniqueExtProcServerName = InProcessServerBuilder.generateName();
    ExternalProcessor proto = ExternalProcessor.newBuilder()
        .setGrpcService(GrpcService.newBuilder()
            .setGoogleGrpc(GrpcService.GoogleGrpc.newBuilder()
                .setTargetUri("in-process:///" + uniqueExtProcServerName)
                .addChannelCredentialsPlugin(Any.newBuilder()
                    .setTypeUrl("type.googleapis.com/envoy.extensions.grpc_service." 
                + "channel_credentials.insecure.v3.InsecureCredentials")
                    .build())
                .build())
            .build())
        .setObservabilityMode(true)
        .build();
    ConfigOrError<ExternalProcessorFilterConfig> configOrError =
        provider.parseFilterConfig(Any.pack(proto), filterContext);
    assertThat(configOrError.errorDetail).isNull();
    ExternalProcessorFilterConfig filterConfig = configOrError.config;

    final List<ProcessingRequest> extProcRequests =
        new java.util.concurrent.CopyOnWriteArrayList<>();
    // External Processor Server
    ExternalProcessorGrpc.ExternalProcessorImplBase extProcImpl;
    extProcImpl = new ExternalProcessorGrpc.ExternalProcessorImplBase() {
      @Override
      @SuppressWarnings("unchecked")
      public StreamObserver<ProcessingRequest> process(
          final StreamObserver<ProcessingResponse> responseObserver) {
        ((ServerCallStreamObserver<ProcessingResponse>) responseObserver).request(100);
        return new StreamObserver<ProcessingRequest>() {
          @Override
          public void onNext(ProcessingRequest request) {
            extProcRequests.add(request);
            if (request.hasRequestHeaders()) {
              responseObserver.onNext(ProcessingResponse.newBuilder()
                  .setRequestHeaders(HeadersResponse.newBuilder().build())
                  .build());
            }
          }

          @Override
          public void onError(Throwable t) {
          }

          @Override
          public void onCompleted() {
            responseObserver.onCompleted();
          }
        };
      }
    };
    grpcCleanup.register(InProcessServerBuilder.forName(uniqueExtProcServerName)
        .addService(extProcImpl)
        .directExecutor()
        .build().start());

    final AtomicBoolean sidecarReady = new AtomicBoolean(true);
    CachedChannelManager channelManager = new CachedChannelManager(config -> {
      return grpcCleanup.register(
          InProcessChannelBuilder.forName(uniqueExtProcServerName)
              .directExecutor()
              .intercept(new ClientInterceptor() {
                @Override
                public <ReqT, RespT> ClientCall<ReqT, RespT> interceptCall(
                    MethodDescriptor<ReqT, RespT> method, CallOptions callOptions, Channel next) {
                  return new io.grpc.ForwardingClientCall.SimpleForwardingClientCall<
                      ReqT, RespT>(next.newCall(method, callOptions)) {
                    @Override
                    public boolean isReady() {
                      return sidecarReady.get();
                    }
                  };
                }
              })
              .build());
    });

    ExternalProcessorClientInterceptor interceptor = new ExternalProcessorClientInterceptor(
        filterConfig, channelManager, scheduler, FAKE_CONTEXT);

    dataPlaneServiceRegistry.addService(ServerServiceDefinition.builder("test.TestService")
        .addMethod(METHOD_SAY_HELLO, ServerCalls.asyncUnaryCall(
            (request, responseObserver) -> {
              responseObserver.onNext("Hello " + request);
              responseObserver.onCompleted();
            }))
        .build());

    ManagedChannel dataPlaneChannel = grpcCleanup.register(
        InProcessChannelBuilder.forName(dataPlaneServerName).directExecutor().build());

    final CountDownLatch readyLatch = new CountDownLatch(1);
    CallOptions callOptions = DEFAULT_CALL_OPTIONS.withExecutor(MoreExecutors.directExecutor());
    ClientCall<String, String> proxyCall =
        interceptCall(interceptor, METHOD_SAY_HELLO, callOptions, dataPlaneChannel);
    proxyCall.start(new ClientCall.Listener<String>() {
      @Override
      public void onReady() {
        readyLatch.countDown();
      }
    }, new Metadata());

    // Wait for activation (sidecar needs to respond to headers)
    assertThat(readyLatch.await(5, TimeUnit.SECONDS)).isTrue();
    assertThat(proxyCall.isReady()).isTrue();

    // Sidecar busy
    sidecarReady.set(false);
    assertThat(proxyCall.isReady()).isFalse();

    assertThat(extProcRequests).isNotEmpty();
    for (ProcessingRequest request : extProcRequests) {
      assertThat(request.getObservabilityMode()).isTrue();
    }
    
    proxyCall.cancel("Cleanup", null);
    channelManager.close();
  }

  @Test
  @SuppressWarnings("unchecked")
  public void givenObservabilityMode_whenUpstreamBusy_thenIsReadyReturnsFalse()
      throws Exception {
    String uniqueExtProcServerName = InProcessServerBuilder.generateName();
    ExternalProcessor proto = ExternalProcessor.newBuilder()
        .setGrpcService(GrpcService.newBuilder()
            .setGoogleGrpc(GrpcService.GoogleGrpc.newBuilder()
                .setTargetUri("in-process:///" + uniqueExtProcServerName)
                .addChannelCredentialsPlugin(Any.newBuilder()
                    .setTypeUrl("type.googleapis.com/envoy.extensions.grpc_service." 
                + "channel_credentials.insecure.v3.InsecureCredentials")
                    .build())
                .build())
            .build())
        .setObservabilityMode(true)
        .build();
    ConfigOrError<ExternalProcessorFilterConfig> configOrError =
        provider.parseFilterConfig(Any.pack(proto), filterContext);
    assertThat(configOrError.errorDetail).isNull();
    ExternalProcessorFilterConfig filterConfig = configOrError.config;

    final List<ProcessingRequest> extProcRequests =
        new java.util.concurrent.CopyOnWriteArrayList<>();
    // External Processor Server
    ExternalProcessorGrpc.ExternalProcessorImplBase extProcImpl;
    extProcImpl = new ExternalProcessorGrpc.ExternalProcessorImplBase() {
      @Override
      @SuppressWarnings("unchecked")
      public StreamObserver<ProcessingRequest> process(
          final StreamObserver<ProcessingResponse> responseObserver) {
        ((ServerCallStreamObserver<ProcessingResponse>) responseObserver).request(100);
        return new StreamObserver<ProcessingRequest>() {
          @Override
          public void onNext(ProcessingRequest request) {
            extProcRequests.add(request);
            if (request.hasRequestHeaders()) {
              responseObserver.onNext(ProcessingResponse.newBuilder()
                  .setRequestHeaders(HeadersResponse.newBuilder().build())
                  .build());
            }
          }

          @Override
          public void onError(Throwable t) {
          }

          @Override
          public void onCompleted() {
            responseObserver.onCompleted();
          }
        };
      }
    };
    grpcCleanup.register(InProcessServerBuilder.forName(uniqueExtProcServerName)
        .addService(extProcImpl)
        .directExecutor()
        .build().start());

    CachedChannelManager channelManager = new CachedChannelManager(config -> {
      return grpcCleanup.register(
          InProcessChannelBuilder.forName(uniqueExtProcServerName)
              .directExecutor()
              .build());
    });

    ExternalProcessorClientInterceptor interceptor = new ExternalProcessorClientInterceptor(
        filterConfig, channelManager, scheduler, FAKE_CONTEXT);

    dataPlaneServiceRegistry.addService(ServerServiceDefinition.builder("test.TestService")
        .addMethod(METHOD_SAY_HELLO, ServerCalls.asyncUnaryCall(
            (request, responseObserver) -> {
              responseObserver.onNext("Hello " + request);
              responseObserver.onCompleted();
            }))
        .build());

    final AtomicBoolean upstreamReady = new AtomicBoolean(true);
    ManagedChannel dataPlaneChannel = grpcCleanup.register(
        InProcessChannelBuilder.forName(dataPlaneServerName)
            .directExecutor()
            .intercept(new ClientInterceptor() {
              @Override
              public <ReqT, RespT> ClientCall<ReqT, RespT> interceptCall(
                  MethodDescriptor<ReqT, RespT> method, CallOptions callOptions, Channel next) {
                return new io.grpc.ForwardingClientCall.SimpleForwardingClientCall<
                    ReqT, RespT>(next.newCall(method, callOptions)) {
                  @Override
                  public boolean isReady() {
                    return upstreamReady.get();
                  }
                };
              }
            })
            .build());

    final CountDownLatch readyLatch = new CountDownLatch(1);
    CallOptions callOptions = DEFAULT_CALL_OPTIONS.withExecutor(MoreExecutors.directExecutor());
    ClientCall<String, String> proxyCall =
        interceptCall(interceptor, METHOD_SAY_HELLO, callOptions, dataPlaneChannel);
    proxyCall.start(new ClientCall.Listener<String>() {
      @Override
      public void onReady() {
        readyLatch.countDown();
      }
    }, new Metadata());

    // Wait for activation (sidecar needs to respond to headers)
    assertThat(readyLatch.await(5, TimeUnit.SECONDS)).isTrue();
    assertThat(proxyCall.isReady()).isTrue();

    // Upstream busy
    upstreamReady.set(false);
    assertThat(proxyCall.isReady()).isFalse();

    assertThat(extProcRequests).isNotEmpty();
    for (ProcessingRequest request : extProcRequests) {
      assertThat(request.getObservabilityMode()).isTrue();
    }

    proxyCall.cancel("Cleanup", null);
    channelManager.close();
  }

  @Test
  @SuppressWarnings("unchecked")
  public void givenNormalMode_whenUpstreamBusy_thenIsReadyReturnsTrue()
      throws Exception {
    String uniqueExtProcServerName = InProcessServerBuilder.generateName();
    ExternalProcessor proto = ExternalProcessor.newBuilder()
        .setGrpcService(GrpcService.newBuilder()
            .setGoogleGrpc(GrpcService.GoogleGrpc.newBuilder()
                .setTargetUri("in-process:///" + uniqueExtProcServerName)
                .addChannelCredentialsPlugin(Any.newBuilder()
                    .setTypeUrl("type.googleapis.com/envoy.extensions.grpc_service." 
                + "channel_credentials.insecure.v3.InsecureCredentials")
                    .build())
                .build())
            .build())
        .setObservabilityMode(false)
        .build();
    ConfigOrError<ExternalProcessorFilterConfig> configOrError =
        provider.parseFilterConfig(Any.pack(proto), filterContext);
    assertThat(configOrError.errorDetail).isNull();
    ExternalProcessorFilterConfig filterConfig = configOrError.config;

    // External Processor Server
    ExternalProcessorGrpc.ExternalProcessorImplBase extProcImpl;
    extProcImpl = new ExternalProcessorGrpc.ExternalProcessorImplBase() {
      @Override
      @SuppressWarnings("unchecked")
      public StreamObserver<ProcessingRequest> process(
          final StreamObserver<ProcessingResponse> responseObserver) {
        ((ServerCallStreamObserver<ProcessingResponse>) responseObserver).request(100);
        return new StreamObserver<ProcessingRequest>() {
          @Override
          public void onNext(ProcessingRequest request) {
            if (request.hasRequestHeaders()) {
              responseObserver.onNext(ProcessingResponse.newBuilder()
                  .setRequestHeaders(HeadersResponse.newBuilder().build())
                  .build());
            }
          }

          @Override
          public void onError(Throwable t) {
          }

          @Override
          public void onCompleted() {
            responseObserver.onCompleted();
          }
        };
      }
    };
    grpcCleanup.register(InProcessServerBuilder.forName(uniqueExtProcServerName)
        .addService(extProcImpl)
        .directExecutor()
        .build().start());

    CachedChannelManager channelManager = new CachedChannelManager(config -> {
      return grpcCleanup.register(
          InProcessChannelBuilder.forName(uniqueExtProcServerName)
              .directExecutor()
              .build());
    });

    ExternalProcessorClientInterceptor interceptor = new ExternalProcessorClientInterceptor(
        filterConfig, channelManager, scheduler, FAKE_CONTEXT);

    dataPlaneServiceRegistry.addService(ServerServiceDefinition.builder("test.TestService")
        .addMethod(METHOD_SAY_HELLO, ServerCalls.asyncUnaryCall(
            (request, responseObserver) -> {
              responseObserver.onNext("Hello " + request);
              responseObserver.onCompleted();
            }))
        .build());

    final AtomicBoolean upstreamReady = new AtomicBoolean(false);
    ManagedChannel dataPlaneChannel = grpcCleanup.register(
        InProcessChannelBuilder.forName(dataPlaneServerName)
            .directExecutor()
            .intercept(new ClientInterceptor() {
              @Override
              public <ReqT, RespT> ClientCall<ReqT, RespT> interceptCall(
                  MethodDescriptor<ReqT, RespT> method, CallOptions callOptions, Channel next) {
                return new io.grpc.ForwardingClientCall.SimpleForwardingClientCall<
                    ReqT, RespT>(next.newCall(method, callOptions)) {
                  @Override
                  public boolean isReady() {
                    return upstreamReady.get();
                  }
                };
              }
            })
            .build());

    final CountDownLatch readyLatch = new CountDownLatch(1);
    CallOptions callOptions = DEFAULT_CALL_OPTIONS.withExecutor(MoreExecutors.directExecutor());
    ClientCall<String, String> proxyCall =
        interceptCall(interceptor, METHOD_SAY_HELLO, callOptions, dataPlaneChannel);
    proxyCall.start(new ClientCall.Listener<String>() {
      @Override
      public void onReady() {
        readyLatch.countDown();
      }
    }, new Metadata());

    // Wait for activation (sidecar needs to respond to headers)
    assertThat(readyLatch.await(5, TimeUnit.SECONDS)).isTrue();
    // Since sidecar is ready, proxyCall.isReady() should return true,
    // ignoring that upstream is busy
    assertThat(proxyCall.isReady()).isTrue();

    proxyCall.cancel("Cleanup", null);
    channelManager.close();
  }

  @Test
  @SuppressWarnings("unchecked")
  public void givenCongestionInExtProc_whenExtProcBecomesReady_thenTriggersOnReady()
      throws Exception {
    ExternalProcessor proto = ExternalProcessor.newBuilder()
        .setGrpcService(GrpcService.newBuilder()
            .setGoogleGrpc(GrpcService.GoogleGrpc.newBuilder()
                .setTargetUri("in-process:///" + extProcServerName)
                .addChannelCredentialsPlugin(Any.newBuilder()
                    .setTypeUrl("type.googleapis.com/envoy.extensions.grpc_service." 
                + "channel_credentials.insecure.v3.InsecureCredentials")
                    .build())
                .build())
            .build())
        .setObservabilityMode(true)
        .build();
    ConfigOrError<ExternalProcessorFilterConfig> configOrError =
        provider.parseFilterConfig(Any.pack(proto), filterContext);
    assertThat(configOrError.errorDetail).isNull();
    ExternalProcessorFilterConfig filterConfig = configOrError.config;

    // External Processor Server
    ExternalProcessorGrpc.ExternalProcessorImplBase extProcImpl;
    extProcImpl = new ExternalProcessorGrpc.ExternalProcessorImplBase() {
      @Override
      @SuppressWarnings("unchecked")
      public StreamObserver<ProcessingRequest> process(
          StreamObserver<ProcessingResponse> responseObserver) {
        ((ServerCallStreamObserver<ProcessingResponse>) responseObserver).request(100);
        return new StreamObserver<ProcessingRequest>() {
          @Override
          public void onNext(ProcessingRequest request) {
          }

          @Override
          public void onError(Throwable t) {
          }

          @Override
          public void onCompleted() {
          }
        };
      }
    };
    grpcCleanup.register(InProcessServerBuilder.forName(extProcServerName)
        .addService(extProcImpl)
        .directExecutor()
        .build().start());

    final AtomicReference<ClientCall.Listener<ProcessingResponse>> sidecarListenerRef =
        new AtomicReference<>();
    CachedChannelManager channelManager = new CachedChannelManager(config -> {
      return grpcCleanup.register(
          InProcessChannelBuilder.forName(extProcServerName)
              .directExecutor()
              .intercept(new ClientInterceptor() {
                @Override
                public <ReqT, RespT> ClientCall<ReqT, RespT> interceptCall(
                    MethodDescriptor<ReqT, RespT> method, CallOptions callOptions, Channel next) {
                  return new io.grpc.ForwardingClientCall.SimpleForwardingClientCall<ReqT, RespT>(
                      next.newCall(method, callOptions)) {
                    @Override
                    public void start(Listener<RespT> responseListener, Metadata headers) {
                      sidecarListenerRef.set((Listener<ProcessingResponse>) responseListener);
                      super.start(responseListener, headers);
                    }
                  };
                }
              })
              .build());
    });

    ExternalProcessorClientInterceptor interceptor = new ExternalProcessorClientInterceptor(
        filterConfig, channelManager, scheduler, FAKE_CONTEXT);

    dataPlaneServiceRegistry.addService(ServerServiceDefinition.builder("test.TestService")
        .addMethod(METHOD_SAY_HELLO, ServerCalls.asyncUnaryCall(
            (request, responseObserver) -> {
              // No-op
            }))
        .build());

    ManagedChannel dataPlaneChannel = grpcCleanup.register(
        InProcessChannelBuilder.forName(dataPlaneServerName).directExecutor().build());

    final CountDownLatch onReadyLatch = new CountDownLatch(1);
    ClientCall.Listener<String> appListener = new ClientCall.Listener<String>() {
      @Override
      public void onReady() {
        onReadyLatch.countDown();
      }
    };
    
    CallOptions callOptions = DEFAULT_CALL_OPTIONS.withExecutor(MoreExecutors.directExecutor());
    ClientCall<String, String> proxyCall =
        interceptCall(interceptor, METHOD_SAY_HELLO, callOptions, dataPlaneChannel);
    proxyCall.start(appListener, new Metadata());

    // Wait for sidecar call to start and listener to be captured
    long startTime = System.currentTimeMillis();
    while (sidecarListenerRef.get() == null && System.currentTimeMillis() - startTime < 5000) {
      Thread.sleep(10);
    }
    assertThat(sidecarListenerRef.get()).isNotNull();

    // Trigger sidecar onReady
    sidecarListenerRef.get().onReady();

    // Verify app listener notified
    assertThat(onReadyLatch.await(5, TimeUnit.SECONDS)).isTrue();
    
    proxyCall.cancel("Cleanup", null);
    channelManager.close();
  }

  @Test
  public void givenExtProcStreamCompleted_whenIsReadyCalled_thenDelegatesToSuper()
      throws Exception {
    String uniqueExtProcServerName = InProcessServerBuilder.generateName();
    String uniqueDataPlaneServerName = InProcessServerBuilder.generateName();

    // 1. Configure ProcessingMode to only send request headers (skip the rest)
    ExternalProcessor proto = createBaseProto(uniqueExtProcServerName)
        .setProcessingMode(ProcessingMode.newBuilder()
            .setRequestHeaderMode(ProcessingMode.HeaderSendMode.SEND)
            .setRequestBodyMode(ProcessingMode.BodySendMode.NONE)
            .setResponseHeaderMode(ProcessingMode.HeaderSendMode.SKIP)
            .setResponseTrailerMode(ProcessingMode.HeaderSendMode.SKIP)
            .build())
        .build();
    ExternalProcessorFilterConfig filterConfig =
        provider.parseFilterConfig(Any.pack(proto), filterContext).config;

    final CountDownLatch sidecarResponseLatch = new CountDownLatch(1);
    ExternalProcessorGrpc.ExternalProcessorImplBase extProcImpl =
        new ExternalProcessorGrpc.ExternalProcessorImplBase() {
          @Override
          public StreamObserver<ProcessingRequest> process(
              StreamObserver<ProcessingResponse> responseObserver) {
            return new StreamObserver<ProcessingRequest>() {
              @Override
              public void onNext(ProcessingRequest request) {
                if (request.hasRequestHeaders()) {
                  responseObserver.onNext(ProcessingResponse.newBuilder()
                      .setRequestHeaders(HeadersResponse.newBuilder().build())
                      .build());
                  responseObserver.onCompleted();
                  sidecarResponseLatch.countDown();
                }
              }

              @Override
              public void onError(Throwable t) {}

              @Override
              public void onCompleted() {
                responseObserver.onCompleted();
              }
            };
          }
        };

    grpcCleanup.register(InProcessServerBuilder.forName(uniqueExtProcServerName)
        .addService(extProcImpl)
        .directExecutor()
        .build().start());

    CachedChannelManager channelManager = new CachedChannelManager(config -> {
      return grpcCleanup.register(InProcessChannelBuilder.forName(uniqueExtProcServerName)
          .directExecutor()
          .build());
    });

    ExternalProcessorClientInterceptor interceptor = new ExternalProcessorClientInterceptor(
        filterConfig, channelManager, scheduler, FAKE_CONTEXT);

    // 2. Custom ClientInterceptor to mock downstream call readiness
    final AtomicBoolean downstreamReady = new AtomicBoolean(true);
    final AtomicInteger downstreamIsReadyCallCount = new AtomicInteger(0);
    ClientInterceptor downstreamMockInterceptor = new ClientInterceptor() {
      @Override
      public <ReqT, RespT> ClientCall<ReqT, RespT> interceptCall(
          MethodDescriptor<ReqT, RespT> method, CallOptions callOptions, Channel next) {
        return new SimpleForwardingClientCall<ReqT, RespT>(next.newCall(method, callOptions)) {
          @Override
          public boolean isReady() {
            downstreamIsReadyCallCount.incrementAndGet();
            return downstreamReady.get();
          }
        };
      }
    };

    MutableHandlerRegistry dataPlaneRegistry = new MutableHandlerRegistry();
    dataPlaneRegistry.addService(ServerServiceDefinition.builder("test.TestService")
        .addMethod(METHOD_SAY_HELLO, ServerCalls.asyncUnaryCall((request, responseObserver) -> {
          // Do not respond immediately to keep the data plane call active
        })).build());

    grpcCleanup.register(InProcessServerBuilder.forName(uniqueDataPlaneServerName)
        .fallbackHandlerRegistry(dataPlaneRegistry)
        .directExecutor()
        .build().start());

    ManagedChannel dataPlaneChannel = grpcCleanup.register(
        InProcessChannelBuilder.forName(uniqueDataPlaneServerName)
            .intercept(downstreamMockInterceptor)
            .directExecutor()
            .build());

    ClientCall<String, String> proxyCall = interceptCall(
        interceptor,
        METHOD_SAY_HELLO,
        DEFAULT_CALL_OPTIONS.withExecutor(MoreExecutors.directExecutor()),
        dataPlaneChannel);

    proxyCall.start(new ClientCall.Listener<String>() {}, new Metadata());
    proxyCall.request(1);

    // 3. Wait for the sidecar response to complete the external processor stream
    assertThat(sidecarResponseLatch.await(5, TimeUnit.SECONDS)).isTrue();

    // 4. Assert that proxyCall.isReady() delegates directly to the downstream call
    downstreamReady.set(true);
    assertThat(proxyCall.isReady()).isTrue();
    assertThat(downstreamIsReadyCallCount.get()).isEqualTo(2);

    downstreamReady.set(false);
    assertThat(proxyCall.isReady()).isFalse();
    assertThat(downstreamIsReadyCallCount.get()).isEqualTo(3);

    proxyCall.cancel("cleanup", null);
    channelManager.close();
  }

  @Test
  public void givenDataPlaneCallIdle_whenIsReadyCalled_thenReturnsFalse() throws Exception {
    String uniqueExtProcServerName = InProcessServerBuilder.generateName();

    ExternalProcessor proto = createBaseProto(uniqueExtProcServerName)
        .setProcessingMode(ProcessingMode.newBuilder()
            .setRequestHeaderMode(ProcessingMode.HeaderSendMode.SEND)
            .build())
        .build();
    ExternalProcessorFilterConfig filterConfig =
        provider.parseFilterConfig(Any.pack(proto), filterContext).config;

    CachedChannelManager channelManager = new CachedChannelManager(config -> {
      return grpcCleanup.register(InProcessChannelBuilder.forName(uniqueExtProcServerName)
          .directExecutor()
          .build());
    });

    ExternalProcessorClientInterceptor interceptor = new ExternalProcessorClientInterceptor(
        filterConfig, channelManager, scheduler, FAKE_CONTEXT);

    ManagedChannel dataPlaneChannel = grpcCleanup.register(
        InProcessChannelBuilder.forName(dataPlaneServerName)
            .directExecutor()
            .build());

    ClientCall<String, String> proxyCall = interceptCall(
        interceptor,
        METHOD_SAY_HELLO,
        DEFAULT_CALL_OPTIONS.withExecutor(MoreExecutors.directExecutor()),
        dataPlaneChannel);

    // Call isReady() before calling start()
    assertThat(proxyCall.isReady()).isFalse();

    channelManager.close();
  }

  // --- Category 14: Ext-proc request draining ---

  @Test
  @SuppressWarnings("unchecked")
  public void testRequestBodyDrainingBypassedWhenRequestBodyModeNone() throws Exception {
    String uniqueExtProcServerName = InProcessServerBuilder.generateName();
    ExternalProcessor proto = ExternalProcessor.newBuilder()
        .setGrpcService(GrpcService.newBuilder()
            .setGoogleGrpc(GrpcService.GoogleGrpc.newBuilder()
                .setTargetUri("in-process:///" + uniqueExtProcServerName)
                .addChannelCredentialsPlugin(Any.newBuilder()
                    .setTypeUrl("type.googleapis.com/envoy.extensions.grpc_service."
                        + "channel_credentials.insecure.v3.InsecureCredentials")
                    .build())
                .build())
            .build())
        .setProcessingMode(ProcessingMode.newBuilder()
            .setRequestBodyMode(ProcessingMode.BodySendMode.NONE)
            .build())
        .build();
    ConfigOrError<ExternalProcessorFilterConfig> configOrError =
        provider.parseFilterConfig(Any.pack(proto), filterContext);
    assertThat(configOrError.errorDetail).isNull();
    ExternalProcessorFilterConfig filterConfig = configOrError.config;

    final CountDownLatch sidecarActionLatch = new CountDownLatch(1);
    final AtomicReference<StreamObserver<ProcessingResponse>> responseObserverRef =
        new AtomicReference<>();
    ExternalProcessorGrpc.ExternalProcessorImplBase extProcImpl =
        new ExternalProcessorGrpc.ExternalProcessorImplBase() {
          @Override
          public StreamObserver<ProcessingRequest> process(
              final StreamObserver<ProcessingResponse> responseObserver) {
            responseObserverRef.set(responseObserver);
            ((ServerCallStreamObserver<ProcessingResponse>) responseObserver).request(100);
            return new StreamObserver<ProcessingRequest>() {
              @Override
              public void onNext(ProcessingRequest request) {
                if (request.hasRequestHeaders()) {
                  responseObserver.onNext(ProcessingResponse.newBuilder()
                      .setRequestHeaders(HeadersResponse.newBuilder().build())
                      .setRequestDrainRequests(true) // Trigger Request Drain
                      .build());
                  sidecarActionLatch.countDown();
                }
              }

              @Override
              public void onError(Throwable t) {}

              @Override
              public void onCompleted() {}
            };
          }
        };
    grpcCleanup.register(InProcessServerBuilder.forName(uniqueExtProcServerName)
        .addService(extProcImpl)
        .directExecutor()
        .build().start());

    CachedChannelManager channelManager = new CachedChannelManager(config -> {
      return grpcCleanup.register(
          InProcessChannelBuilder.forName(uniqueExtProcServerName).directExecutor().build());
    });

    ExternalProcessorClientInterceptor interceptor = new ExternalProcessorClientInterceptor(
        filterConfig, channelManager, scheduler, FAKE_CONTEXT);

    final AtomicReference<StreamObserver<String>> dataPlaneResponseObserverRef =
        new AtomicReference<>();
    dataPlaneServiceRegistry.addService(ServerServiceDefinition.builder("test.TestService")
        .addMethod(METHOD_BIDI_STREAMING, ServerCalls.asyncBidiStreamingCall(
            new ServerCalls.BidiStreamingMethod<String, String>() {
              @Override
              public StreamObserver<String> invoke(StreamObserver<String> responseObserver) {
                dataPlaneResponseObserverRef.set(responseObserver);
                return new StreamObserver<String>() {
                  @Override
                  public void onNext(String value) {}

                  @Override
                  public void onError(Throwable t) {}

                  @Override
                  public void onCompleted() {
                    responseObserver.onCompleted();
                  }
                };
              }
            }))
        .build());

    final List<String> dataPlaneSentMessages = new java.util.concurrent.CopyOnWriteArrayList<>();
    ManagedChannel dataPlaneChannel = grpcCleanup.register(
        InProcessChannelBuilder.forName(dataPlaneServerName)
            .directExecutor()
            .intercept(new ClientInterceptor() {
                @Override
                public <ReqT, RespT> ClientCall<ReqT, RespT> interceptCall(
                    MethodDescriptor<ReqT, RespT> method, CallOptions callOptions, Channel next) {
                  return new io.grpc.ForwardingClientCall.SimpleForwardingClientCall<ReqT, RespT>(
                      next.newCall(method, callOptions)) {
                    @Override
                    public void sendMessage(ReqT message) {
                      try {
                        InputStream stream = (InputStream) message;
                        byte[] bytes = com.google.common.io.ByteStreams.toByteArray(stream);
                        dataPlaneSentMessages.add(
                            new String(bytes, java.nio.charset.StandardCharsets.UTF_8));
                        super.sendMessage((ReqT) new java.io.ByteArrayInputStream(bytes));
                      } catch (IOException e) {
                        throw new RuntimeException(e);
                      }
                    }
                  };
                }
            })
            .build());

    final List<String> appReceivedMessages = new java.util.concurrent.CopyOnWriteArrayList<>();
    final CountDownLatch appMessageLatch = new CountDownLatch(2);
    final CountDownLatch appCloseLatch = new CountDownLatch(1);
    final AtomicReference<Metadata> appReceivedHeaders = new AtomicReference<>();
    final AtomicReference<Status> appReceivedStatus = new AtomicReference<>();

    ClientCall.Listener<String> appListener = new ClientCall.Listener<String>() {
      @Override
      public void onHeaders(Metadata headers) {
        appReceivedHeaders.set(headers);
      }

      @Override
      public void onMessage(String message) {
        appReceivedMessages.add(message);
        appMessageLatch.countDown();
      }

      @Override
      public void onClose(Status status, Metadata trailers) {
        appReceivedStatus.set(status);
        appCloseLatch.countDown();
      }
    };

    CallOptions callOptions = DEFAULT_CALL_OPTIONS.withExecutor(MoreExecutors.directExecutor());
    ClientCall<String, String> proxyCall =
        interceptCall(interceptor, METHOD_BIDI_STREAMING, callOptions, dataPlaneChannel);
    proxyCall.start(appListener, new Metadata());
    proxyCall.request(10);

    assertThat(sidecarActionLatch.await(5, TimeUnit.SECONDS)).isTrue();
    // Wait for the drain signal to be received and processed by client call
    Thread.sleep(100);

    // Call is now in DRAINING state.
    // Send a message. Since request_body_mode is NONE, it should go directly to data plane.
    proxyCall.sendMessage("Hello ExtProc");

    assertThat(dataPlaneSentMessages).containsExactly("Hello ExtProc");

    // Server sends response headers and messages back.
    // Since sendResponseHeaders is true and call is DRAINING, the response headers and messages
    // should be saved.
    StreamObserver<String> upstreamResponseObserver = dataPlaneResponseObserverRef.get();
    upstreamResponseObserver.onNext("Dummy for headers");
    upstreamResponseObserver.onNext("Hello Downstream");

    // Verify that app has not received headers or messages yet (because they are saved
    // since stream is still DRAINING)
    assertThat(appReceivedHeaders.get()).isNull();
    assertThat(appReceivedMessages).isEmpty();

    // Now complete the ext_proc stream
    responseObserverRef.get().onCompleted();
    upstreamResponseObserver.onCompleted();

    // Verify that app receives headers, message, and close
    assertThat(appMessageLatch.await(5, TimeUnit.SECONDS)).isTrue();
    assertThat(appReceivedHeaders.get()).isNotNull();
    assertThat(appReceivedMessages).containsExactly("Dummy for headers", "Hello Downstream");

    assertThat(appCloseLatch.await(5, TimeUnit.SECONDS)).isTrue();
    assertThat(appReceivedStatus.get().isOk()).isTrue();

    channelManager.close();
  }

  @Test
  @SuppressWarnings("unchecked")
  public void testHalfCloseEarlyWhenDrainingAndRequestBodyModeNone() throws Exception {
    String uniqueExtProcServerName = InProcessServerBuilder.generateName();
    ExternalProcessor proto = ExternalProcessor.newBuilder()
        .setGrpcService(GrpcService.newBuilder()
            .setGoogleGrpc(GrpcService.GoogleGrpc.newBuilder()
                .setTargetUri("in-process:///" + uniqueExtProcServerName)
                .addChannelCredentialsPlugin(Any.newBuilder()
                    .setTypeUrl("type.googleapis.com/envoy.extensions.grpc_service."
                        + "channel_credentials.insecure.v3.InsecureCredentials")
                    .build())
                .build())
            .build())
        .setProcessingMode(ProcessingMode.newBuilder()
            .setRequestBodyMode(ProcessingMode.BodySendMode.NONE)
            .build())
        .build();
    ConfigOrError<ExternalProcessorFilterConfig> configOrError =
        provider.parseFilterConfig(Any.pack(proto), filterContext);
    ExternalProcessorFilterConfig filterConfig = configOrError.config;

    final CountDownLatch drainSentLatch = new CountDownLatch(1);
    final AtomicReference<StreamObserver<ProcessingResponse>> extProcResponseObserverRef =
        new AtomicReference<>();
    ExternalProcessorGrpc.ExternalProcessorImplBase extProcImpl =
        new ExternalProcessorGrpc.ExternalProcessorImplBase() {
          @Override
          public StreamObserver<ProcessingRequest> process(
              final StreamObserver<ProcessingResponse> responseObserver) {
            extProcResponseObserverRef.set(responseObserver);
            ((ServerCallStreamObserver<ProcessingResponse>) responseObserver).request(100);
            return new StreamObserver<ProcessingRequest>() {
              @Override
              public void onNext(ProcessingRequest request) {
                if (request.hasRequestHeaders()) {
                  responseObserver.onNext(ProcessingResponse.newBuilder()
                      .setRequestHeaders(HeadersResponse.newBuilder().build())
                      .setRequestDrainRequests(true)
                      .build());
                  drainSentLatch.countDown();
                }
              }

              @Override
              public void onError(Throwable t) {}

              @Override
              public void onCompleted() {}
            };
          }
        };
    grpcCleanup.register(InProcessServerBuilder.forName(uniqueExtProcServerName)
        .addService(extProcImpl)
        .directExecutor()
        .build().start());

    CachedChannelManager channelManager = new CachedChannelManager(config -> {
      return grpcCleanup.register(
          InProcessChannelBuilder.forName(uniqueExtProcServerName).directExecutor().build());
    });

    ExternalProcessorClientInterceptor interceptor = new ExternalProcessorClientInterceptor(
        filterConfig, channelManager, scheduler, FAKE_CONTEXT);

    final CountDownLatch serverHalfClosedLatch = new CountDownLatch(1);
    dataPlaneServiceRegistry.addService(ServerServiceDefinition.builder("test.TestService")
        .addMethod(METHOD_BIDI_STREAMING, ServerCalls.asyncBidiStreamingCall(
            new ServerCalls.BidiStreamingMethod<String, String>() {
              @Override
              public StreamObserver<String> invoke(StreamObserver<String> responseObserver) {
                return new StreamObserver<String>() {
                  @Override
                  public void onNext(String value) {}

                  @Override
                  public void onError(Throwable t) {}

                  @Override
                  public void onCompleted() {
                    serverHalfClosedLatch.countDown();
                    responseObserver.onCompleted();
                  }
                };
              }
            }))
        .build());

    ManagedChannel dataPlaneChannel = grpcCleanup.register(
        InProcessChannelBuilder.forName(dataPlaneServerName).directExecutor().build());

    CallOptions callOptions = DEFAULT_CALL_OPTIONS.withExecutor(MoreExecutors.directExecutor());
    ClientCall<String, String> proxyCall =
        interceptCall(interceptor, METHOD_BIDI_STREAMING, callOptions, dataPlaneChannel);
    proxyCall.start(new ClientCall.Listener<String>() {}, new Metadata());
    proxyCall.request(10);

    assertThat(drainSentLatch.await(5, TimeUnit.SECONDS)).isTrue();

    // Call is now in DRAINING state.
    // Call halfClose(). Since RequestBodyMode is NONE, it should proceed immediately.
    proxyCall.halfClose();

    // Verify downstream server receives half-close IMMEDIATELY, before ext_proc completes.
    assertThat(serverHalfClosedLatch.await(1, TimeUnit.SECONDS)).isTrue();

    // Cleanup ext_proc stream
    if (extProcResponseObserverRef.get() != null) {
      extProcResponseObserverRef.get().onCompleted();
    }
    channelManager.close();
  }

  @Test
  @SuppressWarnings("unchecked")
  public void testHalfCloseEarlyWhenDrainingAndNoMessagesSent() throws Exception {
    String uniqueExtProcServerName = InProcessServerBuilder.generateName();
    ExternalProcessor proto = ExternalProcessor.newBuilder()
        .setGrpcService(GrpcService.newBuilder()
            .setGoogleGrpc(GrpcService.GoogleGrpc.newBuilder()
                .setTargetUri("in-process:///" + uniqueExtProcServerName)
                .addChannelCredentialsPlugin(Any.newBuilder()
                    .setTypeUrl("type.googleapis.com/envoy.extensions.grpc_service."
                        + "channel_credentials.insecure.v3.InsecureCredentials")
                    .build())
                .build())
            .build())
        .setProcessingMode(ProcessingMode.newBuilder()
            .setRequestBodyMode(ProcessingMode.BodySendMode.GRPC)
            .build())
        .build();
    ConfigOrError<ExternalProcessorFilterConfig> configOrError =
        provider.parseFilterConfig(Any.pack(proto), filterContext);
    ExternalProcessorFilterConfig filterConfig = configOrError.config;

    final CountDownLatch drainSentLatch = new CountDownLatch(1);
    final AtomicReference<StreamObserver<ProcessingResponse>> extProcResponseObserverRef =
        new AtomicReference<>();
    ExternalProcessorGrpc.ExternalProcessorImplBase extProcImpl =
        new ExternalProcessorGrpc.ExternalProcessorImplBase() {
          @Override
          public StreamObserver<ProcessingRequest> process(
              final StreamObserver<ProcessingResponse> responseObserver) {
            extProcResponseObserverRef.set(responseObserver);
            ((ServerCallStreamObserver<ProcessingResponse>) responseObserver).request(100);
            return new StreamObserver<ProcessingRequest>() {
              @Override
              public void onNext(ProcessingRequest request) {
                if (request.hasRequestHeaders()) {
                  responseObserver.onNext(ProcessingResponse.newBuilder()
                      .setRequestHeaders(HeadersResponse.newBuilder().build())
                      .setRequestDrainRequests(true)
                      .build());
                  drainSentLatch.countDown();
                }
              }

              @Override
              public void onError(Throwable t) {}

              @Override
              public void onCompleted() {}
            };
          }
        };
    grpcCleanup.register(InProcessServerBuilder.forName(uniqueExtProcServerName)
        .addService(extProcImpl)
        .directExecutor()
        .build().start());

    CachedChannelManager channelManager = new CachedChannelManager(config -> {
      return grpcCleanup.register(
          InProcessChannelBuilder.forName(uniqueExtProcServerName).directExecutor().build());
    });

    ExternalProcessorClientInterceptor interceptor = new ExternalProcessorClientInterceptor(
        filterConfig, channelManager, scheduler, FAKE_CONTEXT);

    final CountDownLatch serverHalfClosedLatch = new CountDownLatch(1);
    dataPlaneServiceRegistry.addService(ServerServiceDefinition.builder("test.TestService")
        .addMethod(METHOD_BIDI_STREAMING, ServerCalls.asyncBidiStreamingCall(
            new ServerCalls.BidiStreamingMethod<String, String>() {
              @Override
              public StreamObserver<String> invoke(StreamObserver<String> responseObserver) {
                return new StreamObserver<String>() {
                  @Override
                  public void onNext(String value) {}

                  @Override
                  public void onError(Throwable t) {}

                  @Override
                  public void onCompleted() {
                    serverHalfClosedLatch.countDown();
                    responseObserver.onCompleted();
                  }
                };
              }
            }))
        .build());

    ManagedChannel dataPlaneChannel = grpcCleanup.register(
        InProcessChannelBuilder.forName(dataPlaneServerName).directExecutor().build());

    CallOptions callOptions = DEFAULT_CALL_OPTIONS.withExecutor(MoreExecutors.directExecutor());
    ClientCall<String, String> proxyCall =
        interceptCall(interceptor, METHOD_BIDI_STREAMING, callOptions, dataPlaneChannel);
    proxyCall.start(new ClientCall.Listener<String>() {}, new Metadata());
    proxyCall.request(10);

    assertThat(drainSentLatch.await(5, TimeUnit.SECONDS)).isTrue();

    // Call is now in DRAINING state. No body messages were sent.
    // Call halfClose(). It should proceed immediately.
    proxyCall.halfClose();

    // Verify downstream server receives half-close IMMEDIATELY.
    assertThat(serverHalfClosedLatch.await(1, TimeUnit.SECONDS)).isTrue();

    // Cleanup
    if (extProcResponseObserverRef.get() != null) {
      extProcResponseObserverRef.get().onCompleted();
    }
    channelManager.close();
  }

  @Test
  @SuppressWarnings("unchecked")
  public void testHalfCloseDeferredWhenDrainingAndMessagesSent() throws Exception {
    String uniqueExtProcServerName = InProcessServerBuilder.generateName();
    ExternalProcessor proto = ExternalProcessor.newBuilder()
        .setGrpcService(GrpcService.newBuilder()
            .setGoogleGrpc(GrpcService.GoogleGrpc.newBuilder()
                .setTargetUri("in-process:///" + uniqueExtProcServerName)
                .addChannelCredentialsPlugin(Any.newBuilder()
                    .setTypeUrl("type.googleapis.com/envoy.extensions.grpc_service."
                        + "channel_credentials.insecure.v3.InsecureCredentials")
                    .build())
                .build())
            .build())
        .setProcessingMode(ProcessingMode.newBuilder()
            .setRequestBodyMode(ProcessingMode.BodySendMode.GRPC)
            .build())
        .build();
    ConfigOrError<ExternalProcessorFilterConfig> configOrError =
        provider.parseFilterConfig(Any.pack(proto), filterContext);
    ExternalProcessorFilterConfig filterConfig = configOrError.config;

    final CountDownLatch headersReceivedLatch = new CountDownLatch(1);
    final CountDownLatch bodyReceivedLatch = new CountDownLatch(1);
    final CountDownLatch filterSentDrainLatch = new CountDownLatch(1);
    final AtomicReference<StreamObserver<ProcessingResponse>> extProcResponseObserverRef =
        new AtomicReference<>();
    ExternalProcessorGrpc.ExternalProcessorImplBase extProcImpl =
        new ExternalProcessorGrpc.ExternalProcessorImplBase() {
          @Override
          public StreamObserver<ProcessingRequest> process(
              final StreamObserver<ProcessingResponse> responseObserver) {
            extProcResponseObserverRef.set(responseObserver);
            ((ServerCallStreamObserver<ProcessingResponse>) responseObserver).request(100);
            return new StreamObserver<ProcessingRequest>() {
              @Override
              public void onNext(ProcessingRequest request) {
                if (request.hasRequestHeaders()) {
                  synchronized (responseObserver) {
                    responseObserver.onNext(ProcessingResponse.newBuilder()
                        .setRequestHeaders(HeadersResponse.newBuilder().build())
                        .build());
                  }
                  headersReceivedLatch.countDown();
                } else if (request.hasRequestBody()) {
                  if (request.getRequestBody().getDrainComplete()) {
                    filterSentDrainLatch.countDown();
                  } else {
                    synchronized (responseObserver) {
                      responseObserver.onNext(ProcessingResponse.newBuilder()
                          .setRequestBody(BodyResponse.newBuilder().build())
                          .setRequestDrainRequests(true)
                          .build());
                    }
                    bodyReceivedLatch.countDown();
                  }
                }
              }

              @Override
              public void onError(Throwable t) {}

              @Override
              public void onCompleted() {}
            };
          }
        };
    grpcCleanup.register(InProcessServerBuilder.forName(uniqueExtProcServerName)
        .addService(extProcImpl)
        .directExecutor()
        .build().start());

    CachedChannelManager channelManager = new CachedChannelManager(config -> {
      return grpcCleanup.register(
          InProcessChannelBuilder.forName(uniqueExtProcServerName).directExecutor().build());
    });

    ExternalProcessorClientInterceptor interceptor = new ExternalProcessorClientInterceptor(
        filterConfig, channelManager, scheduler, FAKE_CONTEXT);

    final CountDownLatch serverHalfClosedLatch = new CountDownLatch(1);
    dataPlaneServiceRegistry.addService(ServerServiceDefinition.builder("test.TestService")
        .addMethod(METHOD_BIDI_STREAMING, ServerCalls.asyncBidiStreamingCall(
            new ServerCalls.BidiStreamingMethod<String, String>() {
              @Override
              public StreamObserver<String> invoke(StreamObserver<String> responseObserver) {
                return new StreamObserver<String>() {
                  @Override
                  public void onNext(String value) {}

                  @Override
                  public void onError(Throwable t) {}

                  @Override
                  public void onCompleted() {
                    serverHalfClosedLatch.countDown();
                    responseObserver.onCompleted();
                  }
                };
              }
            }))
        .build());

    ManagedChannel dataPlaneChannel = grpcCleanup.register(
        InProcessChannelBuilder.forName(dataPlaneServerName).directExecutor().build());

    CallOptions callOptions = DEFAULT_CALL_OPTIONS.withExecutor(MoreExecutors.directExecutor());
    ClientCall<String, String> proxyCall =
        interceptCall(interceptor, METHOD_BIDI_STREAMING, callOptions, dataPlaneChannel);
    proxyCall.start(new ClientCall.Listener<String>() {}, new Metadata());
    proxyCall.request(10);

    assertThat(headersReceivedLatch.await(5, TimeUnit.SECONDS)).isTrue();

    // Send a message. It should go to ext_proc.
    proxyCall.sendMessage("Hello ExtProc");

    assertThat(bodyReceivedLatch.await(5, TimeUnit.SECONDS)).isTrue();

    // Call is now in DRAINING state, and bodyMessageSentToExtProc is true.
    // Call halfClose(). It should NOT proceed immediately.
    proxyCall.halfClose();

    // Verify downstream server has NOT received half-close yet.
    assertThat(serverHalfClosedLatch.await(1, TimeUnit.SECONDS)).isFalse();

    // Wait for filter to send drain_complete
    assertThat(filterSentDrainLatch.await(5, TimeUnit.SECONDS)).isTrue();

    // Now complete the draining handshake by echoing drain_complete
    StreamObserver<ProcessingResponse> extProcRespObserver = extProcResponseObserverRef.get();
    assertThat(extProcRespObserver).isNotNull();
    synchronized (extProcRespObserver) {
      extProcRespObserver.onNext(ProcessingResponse.newBuilder()
          .setRequestBody(BodyResponse.newBuilder()
              .setResponse(CommonResponse.newBuilder()
                  .setBodyMutation(BodyMutation.newBuilder()
                      .setStreamedResponse(StreamedBodyResponse.newBuilder()
                          .setDrainComplete(true)
                          .build())
                      .build())
                  .build())
              .build())
          .build());
    }

    // Verify downstream server now receives half-close.
    assertThat(serverHalfClosedLatch.await(5, TimeUnit.SECONDS)).isTrue();

    // Cleanup ext_proc stream
    synchronized (extProcRespObserver) {
      extProcRespObserver.onCompleted();
    }

    channelManager.close();
  }

  @Test
  @SuppressWarnings("unchecked")
  public void testResponseBodyDrainingBypassedWhenResponseBodyModeNone() throws Exception {
    String uniqueExtProcServerName = InProcessServerBuilder.generateName();
    ExternalProcessor proto = ExternalProcessor.newBuilder()
        .setGrpcService(GrpcService.newBuilder()
            .setGoogleGrpc(GrpcService.GoogleGrpc.newBuilder()
                .setTargetUri("in-process:///" + uniqueExtProcServerName)
                .addChannelCredentialsPlugin(Any.newBuilder()
                    .setTypeUrl("type.googleapis.com/envoy.extensions.grpc_service."
                        + "channel_credentials.insecure.v3.InsecureCredentials")
                    .build())
                .build())
            .build())
        .setProcessingMode(ProcessingMode.newBuilder()
            .setResponseHeaderMode(ProcessingMode.HeaderSendMode.SKIP)
            .setResponseBodyMode(ProcessingMode.BodySendMode.NONE)
            .build())
        .build();
    ConfigOrError<ExternalProcessorFilterConfig> configOrError =
        provider.parseFilterConfig(Any.pack(proto), filterContext);
    assertThat(configOrError.errorDetail).isNull();
    ExternalProcessorFilterConfig filterConfig = configOrError.config;

    final CountDownLatch sidecarActionLatch = new CountDownLatch(1);
    ExternalProcessorGrpc.ExternalProcessorImplBase extProcImpl =
        new ExternalProcessorGrpc.ExternalProcessorImplBase() {
          @Override
          public StreamObserver<ProcessingRequest> process(
              final StreamObserver<ProcessingResponse> responseObserver) {
            ((ServerCallStreamObserver<ProcessingResponse>) responseObserver).request(100);
            return new StreamObserver<ProcessingRequest>() {
              @Override
              public void onNext(ProcessingRequest request) {
                if (request.hasRequestHeaders()) {
                  responseObserver.onNext(ProcessingResponse.newBuilder()
                      .setRequestHeaders(HeadersResponse.newBuilder().build())
                      .setRequestDrainResponses(true) // Trigger Request Drain
                      .build());
                  sidecarActionLatch.countDown();
                }
              }

              @Override
              public void onError(Throwable t) {}

              @Override
              public void onCompleted() {
                responseObserver.onCompleted();
              }
            };
          }
        };
    grpcCleanup.register(InProcessServerBuilder.forName(uniqueExtProcServerName)
        .addService(extProcImpl)
        .directExecutor()
        .build().start());

    CachedChannelManager channelManager = new CachedChannelManager(config -> {
      return grpcCleanup.register(
          InProcessChannelBuilder.forName(uniqueExtProcServerName).directExecutor().build());
    });

    ExternalProcessorClientInterceptor interceptor = new ExternalProcessorClientInterceptor(
        filterConfig, channelManager, scheduler, FAKE_CONTEXT);

    final AtomicReference<StreamObserver<String>> dataPlaneResponseObserverRef =
        new AtomicReference<>();
    dataPlaneServiceRegistry.addService(ServerServiceDefinition.builder("test.TestService")
        .addMethod(METHOD_BIDI_STREAMING, ServerCalls.asyncBidiStreamingCall(
            new ServerCalls.BidiStreamingMethod<String, String>() {
              @Override
              public StreamObserver<String> invoke(StreamObserver<String> responseObserver) {
                dataPlaneResponseObserverRef.set(responseObserver);
                return new StreamObserver<String>() {
                  @Override
                  public void onNext(String value) {}

                  @Override
                  public void onError(Throwable t) {}

                  @Override
                  public void onCompleted() {}
                };
              }
            }))
        .build());

    final List<String> appReceivedMessages = new java.util.concurrent.CopyOnWriteArrayList<>();
    final CountDownLatch appMessageLatch = new CountDownLatch(1);
    ClientCall.Listener<String> appListener = new ClientCall.Listener<String>() {
      @Override
      public void onMessage(String message) {
        appReceivedMessages.add(message);
        appMessageLatch.countDown();
      }
    };

    ManagedChannel dataPlaneChannel = grpcCleanup.register(
        InProcessChannelBuilder.forName(dataPlaneServerName).directExecutor().build());

    CallOptions callOptions = DEFAULT_CALL_OPTIONS.withExecutor(MoreExecutors.directExecutor());
    ClientCall<String, String> proxyCall =
        interceptCall(interceptor, METHOD_BIDI_STREAMING, callOptions, dataPlaneChannel);
    proxyCall.start(appListener, new Metadata());
    proxyCall.request(10);

    assertThat(sidecarActionLatch.await(5, TimeUnit.SECONDS)).isTrue();
    // Wait for the drain signal to be received and processed by client call
    Thread.sleep(100);

    // Send response headers first (they bypass ext_proc because send mode is default SKIP, so
    // they proceed immediately)
    StreamObserver<String> upstreamResponseObserver = dataPlaneResponseObserverRef.get();
    upstreamResponseObserver.onNext("Dummy for headers");
    
    // Now call is in DRAINING state, and savedHeaders is null.
    // Send response body message. Since response_body_mode is NONE, it should go directly
    // downstream.
    upstreamResponseObserver.onNext("Hello Downstream");

    assertThat(appMessageLatch.await(5, TimeUnit.SECONDS)).isTrue();
    assertThat(appReceivedMessages).contains("Hello Downstream");

    proxyCall.cancel("Cleanup", null);
    channelManager.close();
  }

  @Test
  @SuppressWarnings("unchecked")
  public void testResponseHeadersDrainingBypassedWhenResponseHeadersSkip() throws Exception {
    String uniqueExtProcServerName = InProcessServerBuilder.generateName();
    ExternalProcessor proto = ExternalProcessor.newBuilder()
        .setGrpcService(GrpcService.newBuilder()
            .setGoogleGrpc(GrpcService.GoogleGrpc.newBuilder()
                .setTargetUri("in-process:///" + uniqueExtProcServerName)
                .addChannelCredentialsPlugin(Any.newBuilder()
                    .setTypeUrl("type.googleapis.com/envoy.extensions.grpc_service."
                        + "channel_credentials.insecure.v3.InsecureCredentials")
                    .build())
                .build())
            .build())
        .setProcessingMode(ProcessingMode.newBuilder()
            .setResponseHeaderMode(ProcessingMode.HeaderSendMode.SKIP)
            .build())
        .build();
    ConfigOrError<ExternalProcessorFilterConfig> configOrError =
        provider.parseFilterConfig(Any.pack(proto), filterContext);
    assertThat(configOrError.errorDetail).isNull();
    ExternalProcessorFilterConfig filterConfig = configOrError.config;

    final CountDownLatch sidecarActionLatch = new CountDownLatch(1);
    ExternalProcessorGrpc.ExternalProcessorImplBase extProcImpl =
        new ExternalProcessorGrpc.ExternalProcessorImplBase() {
          @Override
          public StreamObserver<ProcessingRequest> process(
              final StreamObserver<ProcessingResponse> responseObserver) {
            ((ServerCallStreamObserver<ProcessingResponse>) responseObserver).request(100);
            return new StreamObserver<ProcessingRequest>() {
              @Override
              public void onNext(ProcessingRequest request) {
                if (request.hasRequestHeaders()) {
                  responseObserver.onNext(ProcessingResponse.newBuilder()
                      .setRequestHeaders(HeadersResponse.newBuilder().build())
                      .setRequestDrainResponses(true) // Trigger Request Drain
                      .build());
                  sidecarActionLatch.countDown();
                }
              }

              @Override
              public void onError(Throwable t) {}

              @Override
              public void onCompleted() {
                responseObserver.onCompleted();
              }
            };
          }
        };
    grpcCleanup.register(InProcessServerBuilder.forName(uniqueExtProcServerName)
        .addService(extProcImpl)
        .directExecutor()
        .build().start());

    CachedChannelManager channelManager = new CachedChannelManager(config -> {
      return grpcCleanup.register(
          InProcessChannelBuilder.forName(uniqueExtProcServerName).directExecutor().build());
    });

    ExternalProcessorClientInterceptor interceptor = new ExternalProcessorClientInterceptor(
        filterConfig, channelManager, scheduler, FAKE_CONTEXT);

    final AtomicReference<StreamObserver<String>> dataPlaneResponseObserverRef =
        new AtomicReference<>();
    dataPlaneServiceRegistry.addService(ServerServiceDefinition.builder("test.TestService")
        .addMethod(METHOD_BIDI_STREAMING, ServerCalls.asyncBidiStreamingCall(
            new ServerCalls.BidiStreamingMethod<String, String>() {
              @Override
              public StreamObserver<String> invoke(StreamObserver<String> responseObserver) {
                dataPlaneResponseObserverRef.set(responseObserver);
                return new StreamObserver<String>() {
                  @Override
                  public void onNext(String value) {}

                  @Override
                  public void onError(Throwable t) {}

                  @Override
                  public void onCompleted() {}
                };
              }
            }))
        .build());

    final CountDownLatch headersLatch = new CountDownLatch(1);
    ClientCall.Listener<String> appListener = new ClientCall.Listener<String>() {
      @Override
      public void onHeaders(Metadata headers) {
        headersLatch.countDown();
      }
    };

    ManagedChannel dataPlaneChannel = grpcCleanup.register(
        InProcessChannelBuilder.forName(dataPlaneServerName).directExecutor().build());

    CallOptions callOptions = DEFAULT_CALL_OPTIONS.withExecutor(MoreExecutors.directExecutor());
    ClientCall<String, String> proxyCall =
        interceptCall(interceptor, METHOD_BIDI_STREAMING, callOptions, dataPlaneChannel);
    proxyCall.start(appListener, new Metadata());
    proxyCall.request(10);

    assertThat(sidecarActionLatch.await(5, TimeUnit.SECONDS)).isTrue();
    // Wait for the drain signal to be received and processed by client call
    Thread.sleep(100);

    // Call is in DRAINING state.
    // Send response headers from server. Since response_header_mode is SKIP, they should go
    // directly downstream.
    StreamObserver<String> upstreamResponseObserver = dataPlaneResponseObserverRef.get();
    upstreamResponseObserver.onNext("Dummy for headers");

    assertThat(headersLatch.await(5, TimeUnit.SECONDS)).isTrue();

    proxyCall.cancel("Cleanup", null);
    channelManager.close();
  }

  @Test
  @SuppressWarnings("unchecked")
  public void testResponseTrailersDrainingBypassedWhenResponseTrailersSkip() throws Exception {
    String uniqueExtProcServerName = InProcessServerBuilder.generateName();
    ExternalProcessor proto = ExternalProcessor.newBuilder()
        .setGrpcService(GrpcService.newBuilder()
            .setGoogleGrpc(GrpcService.GoogleGrpc.newBuilder()
                .setTargetUri("in-process:///" + uniqueExtProcServerName)
                .addChannelCredentialsPlugin(Any.newBuilder()
                    .setTypeUrl("type.googleapis.com/envoy.extensions.grpc_service."
                        + "channel_credentials.insecure.v3.InsecureCredentials")
                    .build())
                .build())
            .build())
        .setProcessingMode(ProcessingMode.newBuilder()
            .setResponseHeaderMode(ProcessingMode.HeaderSendMode.SKIP)
            .setResponseTrailerMode(ProcessingMode.HeaderSendMode.SKIP)
            .build())
        .build();
    ConfigOrError<ExternalProcessorFilterConfig> configOrError =
        provider.parseFilterConfig(Any.pack(proto), filterContext);
    assertThat(configOrError.errorDetail).isNull();
    ExternalProcessorFilterConfig filterConfig = configOrError.config;

    final CountDownLatch sidecarActionLatch = new CountDownLatch(1);
    ExternalProcessorGrpc.ExternalProcessorImplBase extProcImpl =
        new ExternalProcessorGrpc.ExternalProcessorImplBase() {
          @Override
          public StreamObserver<ProcessingRequest> process(
              final StreamObserver<ProcessingResponse> responseObserver) {
            ((ServerCallStreamObserver<ProcessingResponse>) responseObserver).request(100);
            return new StreamObserver<ProcessingRequest>() {
              @Override
              public void onNext(ProcessingRequest request) {
                if (request.hasRequestHeaders()) {
                  responseObserver.onNext(ProcessingResponse.newBuilder()
                      .setRequestHeaders(HeadersResponse.newBuilder().build())
                      .setRequestDrainResponses(true) // Trigger Request Drain
                      .build());
                  sidecarActionLatch.countDown();
                }
              }

              @Override
              public void onError(Throwable t) {}

              @Override
              public void onCompleted() {
                responseObserver.onCompleted();
              }
            };
          }
        };
    grpcCleanup.register(InProcessServerBuilder.forName(uniqueExtProcServerName)
        .addService(extProcImpl)
        .directExecutor()
        .build().start());

    CachedChannelManager channelManager = new CachedChannelManager(config -> {
      return grpcCleanup.register(
          InProcessChannelBuilder.forName(uniqueExtProcServerName).directExecutor().build());
    });

    ExternalProcessorClientInterceptor interceptor = new ExternalProcessorClientInterceptor(
        filterConfig, channelManager, scheduler, FAKE_CONTEXT);

    final AtomicReference<StreamObserver<String>> dataPlaneResponseObserverRef =
        new AtomicReference<>();
    dataPlaneServiceRegistry.addService(ServerServiceDefinition.builder("test.TestService")
        .addMethod(METHOD_BIDI_STREAMING, ServerCalls.asyncBidiStreamingCall(
            new ServerCalls.BidiStreamingMethod<String, String>() {
              @Override
              public StreamObserver<String> invoke(StreamObserver<String> responseObserver) {
                dataPlaneResponseObserverRef.set(responseObserver);
                return new StreamObserver<String>() {
                  @Override
                  public void onNext(String value) {}

                  @Override
                  public void onError(Throwable t) {}

                  @Override
                  public void onCompleted() {}
                };
              }
            }))
        .build());

    final CountDownLatch closeLatch = new CountDownLatch(1);
    ClientCall.Listener<String> appListener = new ClientCall.Listener<String>() {
      @Override
      public void onClose(Status status, Metadata trailers) {
        closeLatch.countDown();
      }
    };

    ManagedChannel dataPlaneChannel = grpcCleanup.register(
        InProcessChannelBuilder.forName(dataPlaneServerName).directExecutor().build());

    CallOptions callOptions = DEFAULT_CALL_OPTIONS.withExecutor(MoreExecutors.directExecutor());
    ClientCall<String, String> proxyCall =
        interceptCall(interceptor, METHOD_BIDI_STREAMING, callOptions, dataPlaneChannel);
    proxyCall.start(appListener, new Metadata());
    proxyCall.request(10);

    assertThat(sidecarActionLatch.await(5, TimeUnit.SECONDS)).isTrue();
    // Wait for the drain signal to be received and processed by client call
    Thread.sleep(100);

    // Call is in DRAINING state.
    // Complete the server call. Since response_trailer_mode is SKIP, onClose should trigger
    // immediately.
    StreamObserver<String> upstreamResponseObserver = dataPlaneResponseObserverRef.get();
    upstreamResponseObserver.onCompleted();

    assertThat(closeLatch.await(5, TimeUnit.SECONDS)).isTrue();

    proxyCall.cancel("Cleanup", null);
    channelManager.close();
  }

  @Test
  @SuppressWarnings("unchecked")
  public void givenRequestDrainActive_whenIsReadyCalled_thenReturnsFalse() throws Exception {
    String uniqueExtProcServerName = InProcessServerBuilder.generateName();
    String uniqueDataPlaneServerName = InProcessServerBuilder.generateName();
    ExternalProcessor proto = ExternalProcessor.newBuilder()
        .setGrpcService(GrpcService.newBuilder()
            .setGoogleGrpc(GrpcService.GoogleGrpc.newBuilder()
                .setTargetUri("in-process:///" + uniqueExtProcServerName)
                .addChannelCredentialsPlugin(Any.newBuilder()
                    .setTypeUrl("type.googleapis.com/envoy.extensions.grpc_service." 
                + "channel_credentials.insecure.v3.InsecureCredentials")
                    .build())
                .build())
            .build())
        .setProcessingMode(ProcessingMode.newBuilder()
            .setRequestBodyMode(ProcessingMode.BodySendMode.GRPC)
            .build())
        .build();
    ConfigOrError<ExternalProcessorFilterConfig> configOrError =
        provider.parseFilterConfig(Any.pack(proto), filterContext);
    assertThat(configOrError.errorDetail).isNull();
    ExternalProcessorFilterConfig filterConfig = configOrError.config;

    final CountDownLatch drainLatch = new CountDownLatch(1);
    ExternalProcessorGrpc.ExternalProcessorImplBase extProcImpl;
    extProcImpl = new ExternalProcessorGrpc.ExternalProcessorImplBase() {
      @Override
      @SuppressWarnings("unchecked")
      public StreamObserver<ProcessingRequest> process(
          final StreamObserver<ProcessingResponse> responseObserver) {
        ((ServerCallStreamObserver<ProcessingResponse>) responseObserver).request(100);
        return new StreamObserver<ProcessingRequest>() {
          @Override
          public void onNext(ProcessingRequest request) {
            if (request.hasRequestHeaders()) {
              responseObserver.onNext(ProcessingResponse.newBuilder()
                  .setRequestDrainRequests(true)
                  .build());
              drainLatch.countDown();
            }
          }

          @Override
          public void onError(Throwable t) {
          }

          @Override
          public void onCompleted() {
            // Don't complete responseObserver immediately to allow test to check draining state
          }
        };
      }
    };
    grpcCleanup.register(InProcessServerBuilder.forName(uniqueExtProcServerName)
        .addService(extProcImpl)
        .directExecutor()
        .build().start());

    CachedChannelManager channelManager = new CachedChannelManager(config -> {
      return grpcCleanup.register(
          InProcessChannelBuilder.forName(uniqueExtProcServerName).directExecutor().build());
    });

    ExternalProcessorClientInterceptor interceptor = new ExternalProcessorClientInterceptor(
        filterConfig, channelManager, scheduler, FAKE_CONTEXT);

    MutableHandlerRegistry uniqueRegistry = new MutableHandlerRegistry();
    grpcCleanup.register(InProcessServerBuilder.forName(uniqueDataPlaneServerName)
        .fallbackHandlerRegistry(uniqueRegistry)
        .directExecutor()
        .build().start());
    uniqueRegistry.addService(ServerServiceDefinition.builder("test.TestService")
        .addMethod(METHOD_SAY_HELLO, ServerCalls.asyncUnaryCall(
            (request, responseObserver) -> {
              responseObserver.onNext("Hello " + request);
              responseObserver.onCompleted();
            }))
        .build());

    ManagedChannel dataPlaneChannel = grpcCleanup.register(
        InProcessChannelBuilder.forName(uniqueDataPlaneServerName).directExecutor().build());

    CallOptions callOptions = DEFAULT_CALL_OPTIONS.withExecutor(MoreExecutors.directExecutor());
    ClientCall<String, String> proxyCall =
        interceptCall(interceptor, METHOD_SAY_HELLO, callOptions, dataPlaneChannel);
    proxyCall.start(new ClientCall.Listener<String>() {}, new Metadata());

    assertThat(drainLatch.await(5, TimeUnit.SECONDS)).isTrue();

    // isReady() must return false during drain.
    // Use a small loop because of SerializingExecutor delay even with directExecutor.
    long start = System.currentTimeMillis();
    while (proxyCall.isReady() && System.currentTimeMillis() - start < 2000) {
      Thread.sleep(10);
    }
    assertThat(proxyCall.isReady()).isFalse();
    
    proxyCall.cancel("Cleanup", null);
    channelManager.close();
  }

  @Test
  @SuppressWarnings("unchecked")
  public void givenDrainingStream_whenExtProcStreamCompletes_thenOnReady() throws Exception {
    String uniqueExtProcServerName =
        "extProc-draining-" + InProcessServerBuilder.generateName();
    String uniqueDataPlaneServerName =
        "dataPlane-draining-" + InProcessServerBuilder.generateName();
    ExternalProcessor proto = ExternalProcessor.newBuilder()
        .setGrpcService(GrpcService.newBuilder()
            .setGoogleGrpc(GrpcService.GoogleGrpc.newBuilder()
                .setTargetUri("in-process:///" + uniqueExtProcServerName)
                .addChannelCredentialsPlugin(Any.newBuilder()
                    .setTypeUrl("type.googleapis.com/envoy.extensions.grpc_service." 
                + "channel_credentials.insecure.v3.InsecureCredentials")
                    .build())
                .build())
            .build())
        .setProcessingMode(ProcessingMode.newBuilder()
            .setRequestBodyMode(ProcessingMode.BodySendMode.GRPC)
            .build())
        .build();
    ConfigOrError<ExternalProcessorFilterConfig> configOrError =
        provider.parseFilterConfig(Any.pack(proto), filterContext);
    assertThat(configOrError.errorDetail).isNull();
    ExternalProcessorFilterConfig filterConfig = configOrError.config;

    // External Processor Server
    final CountDownLatch sidecarFinishLatch = new CountDownLatch(1);
    final CountDownLatch sidecarOnNextLatch = new CountDownLatch(1);
    final CountDownLatch sidecarOnCompletedLatch = new CountDownLatch(1);
    ExternalProcessorGrpc.ExternalProcessorImplBase extProcImpl;
    extProcImpl = new ExternalProcessorGrpc.ExternalProcessorImplBase() {
      @Override
      @SuppressWarnings("unchecked")
      public StreamObserver<ProcessingRequest> process(
          final StreamObserver<ProcessingResponse> responseObserver) {
        ((ServerCallStreamObserver<ProcessingResponse>) responseObserver).request(100);
        return new StreamObserver<ProcessingRequest>() {
          @Override
          public void onNext(ProcessingRequest request) {
            if (request.hasRequestHeaders()) {
              new Thread(() -> {
                synchronized (responseObserver) {
                  responseObserver.onNext(ProcessingResponse.newBuilder()
                      .setRequestDrainRequests(true)
                      .build());
                }
                sidecarOnNextLatch.countDown();
                try {
                  if (sidecarFinishLatch.await(5, TimeUnit.SECONDS)) {
                    synchronized (responseObserver) {
                      responseObserver.onNext(ProcessingResponse.newBuilder()
                          .setRequestBody(BodyResponse.newBuilder()
                              .setResponse(CommonResponse.newBuilder()
                                  .setBodyMutation(BodyMutation.newBuilder()
                                      .setStreamedResponse(StreamedBodyResponse.newBuilder()
                                          .setDrainComplete(true)
                                          .build())
                                      .build())
                                  .build())
                              .build())
                          .build());
                      sidecarOnCompletedLatch.countDown();
                      responseObserver.onCompleted();
                    }
                  }
                } catch (InterruptedException e) {
                  Thread.currentThread().interrupt();
                }
              }).start();
            }
          }

          @Override
          public void onError(Throwable t) {
          }

          @Override
          public void onCompleted() {
          }
        };
      }
    };
    grpcCleanup.register(InProcessServerBuilder.forName(uniqueExtProcServerName)
        .addService(extProcImpl)
        .executor(scheduler)
        .build().start());

    CachedChannelManager channelManager = new CachedChannelManager(config -> {
      return grpcCleanup.register(
          InProcessChannelBuilder.forName(uniqueExtProcServerName).executor(scheduler).build());
    });

    ExternalProcessorClientInterceptor interceptor = new ExternalProcessorClientInterceptor(
        filterConfig, channelManager, scheduler, FAKE_CONTEXT);

    MutableHandlerRegistry uniqueRegistry = new MutableHandlerRegistry();
    grpcCleanup.register(InProcessServerBuilder.forName(uniqueDataPlaneServerName)
        .fallbackHandlerRegistry(uniqueRegistry)
        .directExecutor()
        .build().start());
    final CountDownLatch dataPlaneFinishLatch = new CountDownLatch(1);
    uniqueRegistry.addService(ServerServiceDefinition.builder("test.TestService")
        .addMethod(METHOD_SAY_HELLO, ServerCalls.asyncUnaryCall(
            (request, responseObserver) -> {
              new Thread(() -> {
                try {
                  if (dataPlaneFinishLatch.await(5, TimeUnit.SECONDS)) {
                    responseObserver.onNext("Hello " + request);
                    responseObserver.onCompleted();
                  }
                } catch (InterruptedException e) {
                  Thread.currentThread().interrupt();
                }
              }).start();
            }))
        .build());

    ManagedChannel dataPlaneChannel = grpcCleanup.register(
        InProcessChannelBuilder.forName(uniqueDataPlaneServerName).directExecutor().build());

    final CountDownLatch onReadyLatch = new CountDownLatch(1);
    ClientCall.Listener<String> appListener = new ClientCall.Listener<String>() {
      @Override
      public void onReady() {
        onReadyLatch.countDown();
      }
    };

    CallOptions callOptions = DEFAULT_CALL_OPTIONS.withExecutor(MoreExecutors.directExecutor());
    ClientCall<String, String> proxyCall =
        interceptCall(interceptor, METHOD_SAY_HELLO, callOptions, dataPlaneChannel);
    proxyCall.start(appListener, new Metadata());
    for (int i = 0; i < 10; i++) {
      fakeClock.forwardTime(1, TimeUnit.SECONDS);
    }
    proxyCall.request(1);
    for (int i = 0; i < 10; i++) {
      fakeClock.forwardTime(1, TimeUnit.SECONDS);
    }

    // Wait for sidecar to send drain and test to observe it
    assertThat(sidecarOnNextLatch.await(5, TimeUnit.SECONDS)).isTrue();
    for (int i = 0; i < 10; i++) {
      fakeClock.forwardTime(1, TimeUnit.SECONDS);
    }
    assertThat(proxyCall.isReady()).isFalse();

    // Now let sidecar complete
    sidecarFinishLatch.countDown();
    for (int i = 0; i < 10; i++) {
      fakeClock.forwardTime(1, TimeUnit.SECONDS);
    }

    dataPlaneFinishLatch.countDown();
    for (int i = 0; i < 10; i++) {
      fakeClock.forwardTime(1, TimeUnit.SECONDS);
    }

    assertThat(sidecarOnCompletedLatch.await(5, TimeUnit.SECONDS)).isTrue();
    for (int i = 0; i < 10; i++) {
      fakeClock.forwardTime(1, TimeUnit.SECONDS);
    }

    // After sidecar stream completes, it should trigger onReady and become ready
    assertThat(onReadyLatch.await(5, TimeUnit.SECONDS)).isTrue();
    for (int i = 0; i < 50 && !proxyCall.isReady(); i++) {
      fakeClock.forwardTime(100, TimeUnit.MILLISECONDS);
      Thread.sleep(10);
    }
    assertThat(proxyCall.isReady()).isTrue();

    proxyCall.cancel("Cleanup", null);
    for (int i = 0; i < 10; i++) {
      fakeClock.forwardTime(1, TimeUnit.SECONDS);
    }
    channelManager.close();
    for (int i = 0; i < 10; i++) {
      fakeClock.forwardTime(1, TimeUnit.SECONDS);
    }
  }

  @Test
  public void givenDrainingStream_whenObserverIsNull_thenSendMessageDoesNotQueue()
      throws Exception {
    String uniqueExtProcServerName = InProcessServerBuilder.generateName();
    ExternalProcessor proto = ExternalProcessor.newBuilder()
        .setGrpcService(GrpcService.newBuilder()
            .setGoogleGrpc(GrpcService.GoogleGrpc.newBuilder()
                .setTargetUri("in-process:///" + uniqueExtProcServerName)
                .addChannelCredentialsPlugin(Any.newBuilder()
                    .setTypeUrl("type.googleapis.com/envoy.extensions.grpc_service." 
                + "channel_credentials.insecure.v3.InsecureCredentials")
                    .build())
                .build())
            .build())
        .setProcessingMode(ProcessingMode.newBuilder()
            .setRequestBodyMode(ProcessingMode.BodySendMode.GRPC)
            .build())
        .build();
    ConfigOrError<ExternalProcessorFilterConfig> configOrError =
        provider.parseFilterConfig(Any.pack(proto), filterContext);
    assertThat(configOrError.errorDetail).isNull();
    ExternalProcessorFilterConfig filterConfig = configOrError.config;

    final CountDownLatch drainLatch = new CountDownLatch(1);
    ExternalProcessorGrpc.ExternalProcessorImplBase extProcImpl =
        new ExternalProcessorGrpc.ExternalProcessorImplBase() {
          @Override
          public StreamObserver<ProcessingRequest> process(
              final StreamObserver<ProcessingResponse> responseObserver) {
            ((ServerCallStreamObserver<ProcessingResponse>) responseObserver).request(100);
            return new StreamObserver<ProcessingRequest>() {
              @Override
              public void onNext(ProcessingRequest request) {
                if (request.hasRequestHeaders()) {
                  responseObserver.onNext(ProcessingResponse.newBuilder()
                      .setRequestDrainRequests(true)
                      .build());
                  drainLatch.countDown();
                }
              }

              @Override
              public void onError(Throwable t) {}

              @Override
              public void onCompleted() {}
            };
          }
        };
    grpcCleanup.register(InProcessServerBuilder.forName(uniqueExtProcServerName)
        .addService(extProcImpl)
        .directExecutor()
        .build().start());

    CachedChannelManager channelManager = new CachedChannelManager(config -> {
      return grpcCleanup.register(
          InProcessChannelBuilder.forName(uniqueExtProcServerName).directExecutor().build());
    });

    ExternalProcessorClientInterceptor interceptor = new ExternalProcessorClientInterceptor(
        filterConfig, channelManager, scheduler, FAKE_CONTEXT);

    dataPlaneServiceRegistry.addService(ServerServiceDefinition.builder("test.TestService")
        .addMethod(METHOD_SAY_HELLO, ServerCalls.asyncUnaryCall(
            (request, responseObserver) -> {
              responseObserver.onNext("Hello " + request);
              responseObserver.onCompleted();
            }))
        .build());

    ManagedChannel dataPlaneChannel = grpcCleanup.register(
        InProcessChannelBuilder.forName(dataPlaneServerName).directExecutor().build());

    @SuppressWarnings("unchecked")
    ClientCall<InputStream, String> proxyCall = (ClientCall<InputStream, String>) (ClientCall<?, ?>)
        interceptor.interceptCall(
            METHOD_SAY_HELLO,
            DEFAULT_CALL_OPTIONS.withExecutor(MoreExecutors.directExecutor()),
            dataPlaneChannel);

    proxyCall.start(new ClientCall.Listener<String>() {}, new Metadata());

    assertThat(drainLatch.await(5, TimeUnit.SECONDS)).isTrue();

    // Force the observer to null via reflection to test the false branch
    java.lang.reflect.Field field = proxyCall.getClass()
        .getDeclaredField("extProcClientCallRequestObserver");
    field.setAccessible(true);
    Object originalObserver = field.get(proxyCall);
    field.set(proxyCall, null);

    // Call sendMessage; it should return safely and be ignored without throwing NPE
    proxyCall.sendMessage(new java.io.ByteArrayInputStream(
        "test".getBytes(java.nio.charset.StandardCharsets.UTF_8)));

    // Restore the observer so that cancel() can clean up resources properly
    field.set(proxyCall, originalObserver);

    proxyCall.cancel("Cleanup", null);
    channelManager.close();
  }

  @Test
  @SuppressWarnings("unchecked")
  public void givenDrainingStream_whenExtProcStreamCompletes_thenMessagesProceed()
      throws Exception {
    ExternalProcessor proto = ExternalProcessor.newBuilder()
        .setGrpcService(GrpcService.newBuilder()
            .setGoogleGrpc(GrpcService.GoogleGrpc.newBuilder()
                .setTargetUri("in-process:///" + extProcServerName)
                .addChannelCredentialsPlugin(Any.newBuilder()
                    .setTypeUrl("type.googleapis.com/envoy.extensions.grpc_service." 
                + "channel_credentials.insecure.v3.InsecureCredentials")
                    .build())
                .build())
            .build())
        .setProcessingMode(ProcessingMode.newBuilder()
            .setRequestBodyMode(ProcessingMode.BodySendMode.GRPC)
            .setResponseBodyMode(ProcessingMode.BodySendMode.GRPC)
            .setResponseHeaderMode(ProcessingMode.HeaderSendMode.SEND)
            .setResponseTrailerMode(ProcessingMode.HeaderSendMode.SEND)
            .build())
        .build();
    ConfigOrError<ExternalProcessorFilterConfig> configOrError =
        provider.parseFilterConfig(Any.pack(proto), filterContext);
    assertThat(configOrError.errorDetail).isNull();
    ExternalProcessorFilterConfig filterConfig = configOrError.config;

    // External Processor Server
    final CountDownLatch sidecarFinishLatch = new CountDownLatch(1);
    ExternalProcessorGrpc.ExternalProcessorImplBase extProcImpl;
    extProcImpl = new ExternalProcessorGrpc.ExternalProcessorImplBase() {
      @Override
      @SuppressWarnings("unchecked")
      public StreamObserver<ProcessingRequest> process(
          final StreamObserver<ProcessingResponse> responseObserver) {
        ((ServerCallStreamObserver<ProcessingResponse>) responseObserver).request(100);
        return new StreamObserver<ProcessingRequest>() {
          @Override
          public void onNext(ProcessingRequest request) {
            if (request.hasRequestHeaders()) {
              new Thread(() -> {
                synchronized (responseObserver) {
                  responseObserver.onNext(ProcessingResponse.newBuilder()
                      .setRequestDrainRequests(true)
                      .setRequestDrainResponses(true)
                      .build());
                }
                try {
                  if (sidecarFinishLatch.await(5, TimeUnit.SECONDS)) {
                    synchronized (responseObserver) {
                      responseObserver.onNext(ProcessingResponse.newBuilder()
                          .setRequestBody(BodyResponse.newBuilder()
                              .setResponse(CommonResponse.newBuilder()
                                  .setBodyMutation(BodyMutation.newBuilder()
                                      .setStreamedResponse(StreamedBodyResponse.newBuilder()
                                          .setDrainComplete(true)
                                          .build())
                                      .build())
                                  .build())
                              .build())
                          .build());
                      responseObserver.onNext(ProcessingResponse.newBuilder()
                          .setResponseBody(BodyResponse.newBuilder()
                              .setResponse(CommonResponse.newBuilder()
                                  .setBodyMutation(BodyMutation.newBuilder()
                                      .setStreamedResponse(StreamedBodyResponse.newBuilder()
                                          .setDrainComplete(true)
                                          .build())
                                      .build())
                                  .build())
                              .build())
                          .build());
                      responseObserver.onCompleted();
                    }
                  }
                } catch (InterruptedException e) {
                  Thread.currentThread().interrupt();
                }
              }).start();
            }
          }

          @Override
          public void onError(Throwable t) {
          }

          @Override
          public void onCompleted() {
            // Already handled in the background thread
          }
        };
      }
    };
    grpcCleanup.register(InProcessServerBuilder.forName(extProcServerName)
        .addService(extProcImpl)
        .directExecutor()
        .build().start());

    CachedChannelManager channelManager = new CachedChannelManager(config -> {
      return grpcCleanup.register(
          InProcessChannelBuilder.forName(extProcServerName).directExecutor().build());
    });

    ExternalProcessorClientInterceptor interceptor = new ExternalProcessorClientInterceptor(
        filterConfig, channelManager, scheduler, FAKE_CONTEXT);

    final AtomicReference<String> dataPlaneReceivedMessage = new AtomicReference<>();
    final CountDownLatch dataPlaneLatch = new CountDownLatch(1);
    final CountDownLatch dataPlaneFinishLatch = new CountDownLatch(1);
    dataPlaneServiceRegistry.addService(ServerServiceDefinition.builder("test.TestService")
        .addMethod(METHOD_SAY_HELLO, ServerCalls.asyncUnaryCall(
            (request, responseObserver) -> {
              dataPlaneReceivedMessage.set(request);
              new Thread(() -> {
                try {
                  if (dataPlaneFinishLatch.await(5, TimeUnit.SECONDS)) {
                    responseObserver.onNext("Direct Response");
                    responseObserver.onCompleted();
                    dataPlaneLatch.countDown();
                  }
                } catch (InterruptedException e) {
                  Thread.currentThread().interrupt();
                }
              }).start();
            }))
        .build());

    ManagedChannel dataPlaneChannel = grpcCleanup.register(
        InProcessChannelBuilder.forName(dataPlaneServerName).directExecutor().build());

    final AtomicReference<String> appReceivedMessage = new AtomicReference<>();
    final CountDownLatch appLatch = new CountDownLatch(1);
    ClientCall.Listener<String> appListener = new ClientCall.Listener<String>() {
      @Override
      public void onMessage(String message) {
        appReceivedMessage.set(message);
        appLatch.countDown();
      }
    };
    
    CallOptions callOptions = DEFAULT_CALL_OPTIONS.withExecutor(MoreExecutors.directExecutor());
    ClientCall<String, String> proxyCall =
        interceptCall(interceptor, METHOD_SAY_HELLO, callOptions, dataPlaneChannel);
    proxyCall.start(appListener, new Metadata());

    // Wait for drain to be processed
    long startTime = System.currentTimeMillis();
    while (proxyCall.isReady() && System.currentTimeMillis() - startTime < 5000) {
      Thread.sleep(10);
    }
    assertThat(proxyCall.isReady()).isFalse();

    // Request messages from server while stream is draining (and sidecar not ready)
    proxyCall.request(1);

    // Now let sidecar complete
    sidecarFinishLatch.countDown();

    // Wait for it to become ready again
    startTime = System.currentTimeMillis();
    while (!proxyCall.isReady() && System.currentTimeMillis() - startTime < 5000) {
      Thread.sleep(10);
    }
    assertThat(proxyCall.isReady()).isTrue();

    // 1. Verify application message is forwarded to data plane WITHOUT sidecar contact
    proxyCall.sendMessage("Direct Message");
    proxyCall.halfClose();

    // Let data plane finish
    dataPlaneFinishLatch.countDown();

    assertThat(dataPlaneLatch.await(5, TimeUnit.SECONDS)).isTrue();
    assertThat(dataPlaneReceivedMessage.get()).isEqualTo("Direct Message");
    
    // 2. Verify server response is delivered to application WITHOUT sidecar call
    assertThat(appLatch.await(5, TimeUnit.SECONDS)).isTrue();
    assertThat(appReceivedMessage.get()).isEqualTo("Direct Response");
    
    proxyCall.cancel("Cleanup", null);
    channelManager.close();
  }

  @Test
  @SuppressWarnings("unchecked")
  public void
      drainingStartsBeforeRequestHeaders_whenAppSendsAndHalfCloses_thenBufferedAndDelivered()
      throws Exception {
    ExternalProcessor proto = ExternalProcessor.newBuilder()
        .setGrpcService(GrpcService.newBuilder()
            .setGoogleGrpc(GrpcService.GoogleGrpc.newBuilder()
                .setTargetUri("in-process:///" + extProcServerName)
                .addChannelCredentialsPlugin(Any.newBuilder()
                    .setTypeUrl("type.googleapis.com/envoy.extensions.grpc_service." 
                + "channel_credentials.insecure.v3.InsecureCredentials")
                    .build())
                .build())
            .build())
        .setProcessingMode(ProcessingMode.newBuilder()
            .setRequestBodyMode(ProcessingMode.BodySendMode.GRPC)
            .setResponseHeaderMode(ProcessingMode.HeaderSendMode.SEND)
            .setResponseTrailerMode(ProcessingMode.HeaderSendMode.SEND)
            .build())
        .build();
    ConfigOrError<ExternalProcessorFilterConfig> configOrError =
        provider.parseFilterConfig(Any.pack(proto), filterContext);
    assertThat(configOrError.errorDetail).isNull();
    ExternalProcessorFilterConfig filterConfig = configOrError.config;

    // External Processor Server
    final AtomicReference<StreamObserver<ProcessingResponse>> extProcResponseObserverRef =
        new AtomicReference<>();
    final CountDownLatch filterSentDrainLatch = new CountDownLatch(1);
    final AtomicInteger extProcReceivedBodyCount = new AtomicInteger(0);
    ExternalProcessorGrpc.ExternalProcessorImplBase extProcImpl;
    extProcImpl = new ExternalProcessorGrpc.ExternalProcessorImplBase() {
      @Override
      @SuppressWarnings("unchecked")
      public StreamObserver<ProcessingRequest> process(
          final StreamObserver<ProcessingResponse> responseObserver) {
        extProcResponseObserverRef.set(responseObserver);
        ((ServerCallStreamObserver<ProcessingResponse>) responseObserver).request(100);
        return new StreamObserver<ProcessingRequest>() {
          @Override
          public void onNext(ProcessingRequest request) {
            if (request.hasRequestHeaders()) {
              new Thread(() -> {
                synchronized (responseObserver) {
                  responseObserver.onNext(ProcessingResponse.newBuilder()
                      .setRequestHeaders(HeadersResponse.newBuilder()
                          .setResponse(CommonResponse.newBuilder()
                              .setHeaderMutation(HeaderMutation.newBuilder()
                                  .addSetHeaders(
                                      io.envoyproxy.envoy.config.core.v3.HeaderValueOption
                                          .newBuilder()
                                          .setHeader(
                                              io.envoyproxy.envoy.config.core.v3.HeaderValue
                                                  .newBuilder()
                                                  .setKey("x-mutated")
                                                  .setValue("true")
                                                  .build())
                                          .build())
                                  .build())
                              .build())
                          .build())
                      .setRequestDrainRequests(true)
                      .build());
                }
              }).start();
            } else if (request.hasRequestBody()) {
              if (request.getRequestBody().getDrainComplete()) {
                filterSentDrainLatch.countDown();
              } else {
                extProcReceivedBodyCount.incrementAndGet();
              }
            }
          }

          @Override
          public void onError(Throwable t) {
          }

          @Override
          public void onCompleted() {
          }
        };
      }
    };
    grpcCleanup.register(InProcessServerBuilder.forName(extProcServerName)
        .addService(extProcImpl)
        .directExecutor()
        .build().start());

    CachedChannelManager channelManager = new CachedChannelManager(config -> {
      return grpcCleanup.register(
          InProcessChannelBuilder.forName(extProcServerName).directExecutor().build());
    });

    ExternalProcessorClientInterceptor interceptor = new ExternalProcessorClientInterceptor(
        filterConfig, channelManager, scheduler, FAKE_CONTEXT);

    final AtomicReference<Metadata> capturedHeaders = new AtomicReference<>();
    final List<String> dataPlaneReceivedMessages =
        new java.util.concurrent.CopyOnWriteArrayList<>();
    final CountDownLatch dataPlaneLatch = new CountDownLatch(1);
    dataPlaneServiceRegistry.addService(ServerInterceptors.intercept(
        ServerServiceDefinition.builder("test.TestService")
            .addMethod(METHOD_CLIENT_STREAMING, ServerCalls.asyncClientStreamingCall(
                new ServerCalls.ClientStreamingMethod<String, String>() {
                  @Override
                  public StreamObserver<String> invoke(StreamObserver<String> responseObserver) {
                    return new StreamObserver<String>() {
                      @Override
                      public void onNext(String value) {
                        dataPlaneReceivedMessages.add(value);
                      }

                      @Override
                      public void onError(Throwable t) {
                      }

                      @Override
                      public void onCompleted() {
                        responseObserver.onNext("Direct Response");
                        responseObserver.onCompleted();
                        dataPlaneLatch.countDown();
                      }
                    };
                  }
                }))
            .build(),
        new ServerInterceptor() {
          @Override
          public <ReqT, RespT> ServerCall.Listener<ReqT> interceptCall(
              ServerCall<ReqT, RespT> call, Metadata headers, ServerCallHandler<ReqT, RespT> next) {
            capturedHeaders.set(headers);
            return next.startCall(call, headers);
          }
        }));

    ManagedChannel dataPlaneChannel = grpcCleanup.register(
        InProcessChannelBuilder.forName(dataPlaneServerName).directExecutor().build());

    final AtomicReference<String> appReceivedMessage = new AtomicReference<>();
    final CountDownLatch appLatch = new CountDownLatch(1);
    ClientCall.Listener<String> appListener = new ClientCall.Listener<String>() {
      @Override
      public void onMessage(String message) {
        appReceivedMessage.set(message);
        appLatch.countDown();
      }
    };
    
    CallOptions callOptions = DEFAULT_CALL_OPTIONS.withExecutor(MoreExecutors.directExecutor());
    ClientCall<String, String> proxyCall =
        interceptCall(interceptor, METHOD_CLIENT_STREAMING, callOptions, dataPlaneChannel);
    proxyCall.start(appListener, new Metadata());

    // Wait for drain to be processed
    assertThat(filterSentDrainLatch.await(5, TimeUnit.SECONDS)).isTrue();
    assertThat(proxyCall.isReady()).isFalse();

    // Send message and half-close concurrently during drain state
    final CountDownLatch appActionLatch = new CountDownLatch(1);
    new Thread(() -> {
      proxyCall.sendMessage("App Message During Drain");
      proxyCall.halfClose();
      appActionLatch.countDown();
    }).start();

    assertThat(appActionLatch.await(5, TimeUnit.SECONDS)).isTrue();

    // Assert that it was NOT received by extProc
    assertThat(extProcReceivedBodyCount.get()).isEqualTo(0);

    // Now let sidecar complete
    StreamObserver<ProcessingResponse> extProcRespObserver = extProcResponseObserverRef.get();
    assertThat(extProcRespObserver).isNotNull();
    synchronized (extProcRespObserver) {
      extProcRespObserver.onNext(ProcessingResponse.newBuilder()
          .setRequestBody(BodyResponse.newBuilder()
              .setResponse(CommonResponse.newBuilder()
                  .setBodyMutation(BodyMutation.newBuilder()
                      .setStreamedResponse(StreamedBodyResponse.newBuilder()
                          .setDrainComplete(true)
                          .build())
                      .build())
                  .build())
              .build())
          .build());
      extProcRespObserver.onCompleted();
    }

    // Request response from data plane
    proxyCall.request(1);

    assertThat(dataPlaneLatch.await(5, TimeUnit.SECONDS)).isTrue();
    
    // Verify the exact messages and their delivery order at data plane server
    assertThat(dataPlaneReceivedMessages).containsExactly(
        "App Message During Drain"
    ).inOrder();
    Metadata.Key<String> mutatedKey =
        Metadata.Key.of("x-mutated", Metadata.ASCII_STRING_MARSHALLER);
    assertThat(capturedHeaders.get().get(mutatedKey)).isEqualTo("true");
    
    assertThat(appLatch.await(5, TimeUnit.SECONDS)).isTrue();
    assertThat(appReceivedMessage.get()).isEqualTo("Direct Response");
    
    proxyCall.cancel("Cleanup", null);
    channelManager.close();
  }

  @Test
  @SuppressWarnings("unchecked")
  public void drainingStartsAfterRequestHeaders_whenAppSendsAndHalfCloses_thenBufferedAndDelivered()
      throws Exception {
    ExternalProcessor proto = ExternalProcessor.newBuilder()
        .setGrpcService(GrpcService.newBuilder()
            .setGoogleGrpc(GrpcService.GoogleGrpc.newBuilder()
                .setTargetUri("in-process:///" + extProcServerName)
                .addChannelCredentialsPlugin(Any.newBuilder()
                    .setTypeUrl("type.googleapis.com/envoy.extensions.grpc_service." 
                + "channel_credentials.insecure.v3.InsecureCredentials")
                    .build())
                .build())
            .build())
        .setProcessingMode(ProcessingMode.newBuilder()
            .setRequestBodyMode(ProcessingMode.BodySendMode.GRPC)
            .setResponseHeaderMode(ProcessingMode.HeaderSendMode.SEND)
            .setResponseTrailerMode(ProcessingMode.HeaderSendMode.SEND)
            .build())
        .build();
    ConfigOrError<ExternalProcessorFilterConfig> configOrError =
        provider.parseFilterConfig(Any.pack(proto), filterContext);
    assertThat(configOrError.errorDetail).isNull();
    ExternalProcessorFilterConfig filterConfig = configOrError.config;

    // External Processor Server
    final AtomicReference<StreamObserver<ProcessingResponse>> extProcResponseObserverRef =
        new AtomicReference<>();
    final CountDownLatch filterSentDrainLatch = new CountDownLatch(1);
    final CountDownLatch drainCompletedLatch = new CountDownLatch(1);
    final CountDownLatch extProcReceivedBodyLatch = new CountDownLatch(1);
    final CountDownLatch mutatedBodyDeliveredLatch = new CountDownLatch(1);
    
    ExternalProcessorGrpc.ExternalProcessorImplBase extProcImpl;
    extProcImpl = new ExternalProcessorGrpc.ExternalProcessorImplBase() {
      @Override
      @SuppressWarnings("unchecked")
      public StreamObserver<ProcessingRequest> process(
          final StreamObserver<ProcessingResponse> responseObserver) {
        extProcResponseObserverRef.set(responseObserver);
        ((ServerCallStreamObserver<ProcessingResponse>) responseObserver).request(100);
        return new StreamObserver<ProcessingRequest>() {
          @Override
          public void onNext(ProcessingRequest request) {
            if (request.hasRequestHeaders()) {
              synchronized (responseObserver) {
                responseObserver.onNext(ProcessingResponse.newBuilder()
                    .setRequestHeaders(HeadersResponse.newBuilder().build())
                    .build());
              }
            } else if (request.hasRequestBody()) {
              if (request.getRequestBody().getDrainComplete()) {
                filterSentDrainLatch.countDown();
              } else {
                extProcReceivedBodyLatch.countDown();
                new Thread(() -> {
                  synchronized (responseObserver) {
                    responseObserver.onNext(ProcessingResponse.newBuilder()
                        .setRequestBody(BodyResponse.newBuilder()
                            .setResponse(CommonResponse.newBuilder()
                                .setBodyMutation(BodyMutation.newBuilder()
                                    .setStreamedResponse(StreamedBodyResponse.newBuilder()
                                        .setBody(ByteString.copyFromUtf8("Mutated Message 1"))
                                        .build())
                                    .build())
                                .build())
                            .build())
                        .setRequestDrainRequests(true)
                        .build());
                  }
                }).start();
              }
            }
          }

          @Override
          public void onError(Throwable t) {
          }

          @Override
          public void onCompleted() {
          }
        };
      }
    };
    grpcCleanup.register(InProcessServerBuilder.forName(extProcServerName)
        .addService(extProcImpl)
        .directExecutor()
        .build().start());

    CachedChannelManager channelManager = new CachedChannelManager(config -> {
      return grpcCleanup.register(
          InProcessChannelBuilder.forName(extProcServerName).directExecutor().build());
    });

    ExternalProcessorClientInterceptor interceptor = new ExternalProcessorClientInterceptor(
        filterConfig, channelManager, scheduler, FAKE_CONTEXT);

    final List<String> dataPlaneReceivedMessages =
        new java.util.concurrent.CopyOnWriteArrayList<>();
    final CountDownLatch dataPlaneLatch = new CountDownLatch(1);
    dataPlaneServiceRegistry.addService(ServerServiceDefinition.builder("test.TestService")
        .addMethod(METHOD_CLIENT_STREAMING, ServerCalls.asyncClientStreamingCall(
            new ServerCalls.ClientStreamingMethod<String, String>() {
              @Override
              public StreamObserver<String> invoke(StreamObserver<String> responseObserver) {
                return new StreamObserver<String>() {
                  @Override
                  public void onNext(String value) {
                    dataPlaneReceivedMessages.add(value);
                    if (value.equals("Mutated Message 1")) {
                      mutatedBodyDeliveredLatch.countDown();
                    }
                  }

                  @Override
                  public void onError(Throwable t) {
                  }

                  @Override
                  public void onCompleted() {
                    responseObserver.onNext("Direct Response");
                    responseObserver.onCompleted();
                    dataPlaneLatch.countDown();
                  }
                };
              }
            }))
        .build());

    ManagedChannel dataPlaneChannel = grpcCleanup.register(
        InProcessChannelBuilder.forName(dataPlaneServerName).directExecutor().build());

    final AtomicReference<String> appReceivedMessage = new AtomicReference<>();
    final CountDownLatch appLatch = new CountDownLatch(1);
    ClientCall.Listener<String> appListener = new ClientCall.Listener<String>() {
      @Override
      public void onMessage(String message) {
        appReceivedMessage.set(message);
        appLatch.countDown();
      }
    };
    
    CallOptions callOptions = DEFAULT_CALL_OPTIONS.withExecutor(MoreExecutors.directExecutor());
    ClientCall<String, String> proxyCall =
        interceptCall(interceptor, METHOD_CLIENT_STREAMING, callOptions, dataPlaneChannel);
    proxyCall.start(appListener, new Metadata());
    proxyCall.request(1);

    // Send original message 1
    proxyCall.sendMessage("Original Message 1");

    // Wait until ext-proc receives it and mutated body is delivered downstream
    assertThat(extProcReceivedBodyLatch.await(5, TimeUnit.SECONDS)).isTrue();
    assertThat(mutatedBodyDeliveredLatch.await(5, TimeUnit.SECONDS)).isTrue();

    // Verify proxyCall is in draining (i.e. isReady is false)
    assertThat(filterSentDrainLatch.await(5, TimeUnit.SECONDS)).isTrue();
    assertThat(proxyCall.isReady()).isFalse();

    // Send message and half-close concurrently during drain state
    final CountDownLatch appActionLatch = new CountDownLatch(1);
    new Thread(() -> {
      proxyCall.sendMessage("App Message During Drain");
      proxyCall.halfClose();
      appActionLatch.countDown();
    }).start();

    assertThat(appActionLatch.await(5, TimeUnit.SECONDS)).isTrue();

    // Verify the message during drain has NOT been delivered to the data plane server yet
    assertThat(dataPlaneReceivedMessages).containsExactly("Mutated Message 1");

    // Now let sidecar complete
    StreamObserver<ProcessingResponse> extProcRespObserver = extProcResponseObserverRef.get();
    assertThat(extProcRespObserver).isNotNull();
    synchronized (extProcRespObserver) {
      extProcRespObserver.onNext(ProcessingResponse.newBuilder()
          .setRequestBody(BodyResponse.newBuilder()
              .setResponse(CommonResponse.newBuilder()
                  .setBodyMutation(BodyMutation.newBuilder()
                      .setStreamedResponse(StreamedBodyResponse.newBuilder()
                          .setDrainComplete(true)
                          .build())
                      .build())
                  .build())
              .build())
          .build());
      extProcRespObserver.onCompleted();
      drainCompletedLatch.countDown();
    }

    // Wait for the control stream drain to be fully completed
    assertThat(drainCompletedLatch.await(5, TimeUnit.SECONDS)).isTrue();

    // Request response from data plane
    proxyCall.request(1);

    assertThat(dataPlaneLatch.await(5, TimeUnit.SECONDS)).isTrue();
    
    // Verify the exact messages and their delivery order at data plane server
    assertThat(dataPlaneReceivedMessages).containsExactly(
        "Mutated Message 1", "App Message During Drain"
    ).inOrder();
    
    assertThat(appLatch.await(5, TimeUnit.SECONDS)).isTrue();
    assertThat(appReceivedMessage.get()).isEqualTo("Direct Response");
    
    proxyCall.cancel("Cleanup", null);
    channelManager.close();
  }

  @Test
  @SuppressWarnings("unchecked")
  public void drainingStartsBeforeResponseHeaders_whenUpstreamResponds_thenBufferedAndDelivered()
      throws Exception {
    ExternalProcessor proto = ExternalProcessor.newBuilder()
        .setGrpcService(GrpcService.newBuilder()
            .setGoogleGrpc(GrpcService.GoogleGrpc.newBuilder()
                .setTargetUri("in-process:///" + extProcServerName)
                .addChannelCredentialsPlugin(Any.newBuilder()
                    .setTypeUrl("type.googleapis.com/envoy.extensions.grpc_service." 
                + "channel_credentials.insecure.v3.InsecureCredentials")
                    .build())
                .build())
            .build())
        .setProcessingMode(ProcessingMode.newBuilder()
            .setResponseBodyMode(ProcessingMode.BodySendMode.GRPC)
            .setResponseHeaderMode(ProcessingMode.HeaderSendMode.SEND)
            .setResponseTrailerMode(ProcessingMode.HeaderSendMode.SEND)
            .build())
        .build();
    ConfigOrError<ExternalProcessorFilterConfig> configOrError =
        provider.parseFilterConfig(Any.pack(proto), filterContext);
    assertThat(configOrError.errorDetail).isNull();
    ExternalProcessorFilterConfig filterConfig = configOrError.config;

    // External Processor Server
    final AtomicReference<StreamObserver<ProcessingResponse>> extProcResponseObserverRef =
        new AtomicReference<>();
    final CountDownLatch filterSentDrainLatch = new CountDownLatch(1);
    final CountDownLatch drainCompletedLatch = new CountDownLatch(1);
    ExternalProcessorGrpc.ExternalProcessorImplBase extProcImpl;
    extProcImpl = new ExternalProcessorGrpc.ExternalProcessorImplBase() {
      @Override
      @SuppressWarnings("unchecked")
      public StreamObserver<ProcessingRequest> process(
          final StreamObserver<ProcessingResponse> responseObserver) {
        extProcResponseObserverRef.set(responseObserver);
        ((ServerCallStreamObserver<ProcessingResponse>) responseObserver).request(100);
        return new StreamObserver<ProcessingRequest>() {
          @Override
          public void onNext(ProcessingRequest request) {
            if (request.hasRequestHeaders()) {
              new Thread(() -> {
                synchronized (responseObserver) {
                  responseObserver.onNext(ProcessingResponse.newBuilder()
                      .setRequestHeaders(HeadersResponse.newBuilder().build())
                      .setRequestDrainResponses(true)
                      .build());
                }
              }).start();
            } else if (request.hasResponseBody()) {
              if (request.getResponseBody().getDrainComplete()) {
                filterSentDrainLatch.countDown();
              }
            }
          }

          @Override
          public void onError(Throwable t) {
          }

          @Override
          public void onCompleted() {
            synchronized (responseObserver) {
              responseObserver.onCompleted();
            }
            drainCompletedLatch.countDown();
          }
        };
      }
    };
    grpcCleanup.register(InProcessServerBuilder.forName(extProcServerName)
        .addService(extProcImpl)
        .directExecutor()
        .build().start());

    CachedChannelManager channelManager = new CachedChannelManager(config -> {
      return grpcCleanup.register(
          InProcessChannelBuilder.forName(extProcServerName).directExecutor().build());
    });

    ExternalProcessorClientInterceptor interceptor = new ExternalProcessorClientInterceptor(
        filterConfig, channelManager, scheduler, FAKE_CONTEXT);

    final AtomicReference<StreamObserver<String>> dataPlaneResponseObserverRef =
        new AtomicReference<>();
    final CountDownLatch dataPlaneCallStartedLatch = new CountDownLatch(1);
    dataPlaneServiceRegistry.addService(ServerServiceDefinition.builder("test.TestService")
        .addMethod(METHOD_BIDI_STREAMING, ServerCalls.asyncBidiStreamingCall(
            new ServerCalls.BidiStreamingMethod<String, String>() {
              @Override
              public StreamObserver<String> invoke(StreamObserver<String> responseObserver) {
                dataPlaneResponseObserverRef.set(responseObserver);
                dataPlaneCallStartedLatch.countDown();
                return new StreamObserver<String>() {
                  @Override
                  public void onNext(String value) {
                  }

                  @Override
                  public void onError(Throwable t) {
                  }

                  @Override
                  public void onCompleted() {
                  }
                };
              }
            }))
        .build());

    ManagedChannel dataPlaneChannel = grpcCleanup.register(
        InProcessChannelBuilder.forName(dataPlaneServerName).directExecutor().build());

    final List<String> appReceivedMessages = new java.util.concurrent.CopyOnWriteArrayList<>();
    final AtomicReference<Metadata> appReceivedHeaders = new AtomicReference<>();
    final AtomicReference<Status> appReceivedStatus = new AtomicReference<>();
    final AtomicReference<Metadata> appReceivedTrailers = new AtomicReference<>();
    final CountDownLatch appCloseLatch = new CountDownLatch(1);
    ClientCall.Listener<String> appListener = new ClientCall.Listener<String>() {
      @Override
      public void onHeaders(Metadata headers) {
        appReceivedHeaders.set(headers);
      }

      @Override
      public void onMessage(String message) {
        appReceivedMessages.add(message);
      }

      @Override
      public void onClose(Status status, Metadata trailers) {
        appReceivedStatus.set(status);
        appReceivedTrailers.set(trailers);
        appCloseLatch.countDown();
      }
    };
    
    CallOptions callOptions = DEFAULT_CALL_OPTIONS.withExecutor(MoreExecutors.directExecutor());
    ClientCall<String, String> proxyCall =
        interceptCall(interceptor, METHOD_BIDI_STREAMING, callOptions, dataPlaneChannel);
    proxyCall.start(appListener, new Metadata());

    // Request messages from server
    proxyCall.request(10);

    // Wait for drain to be processed
    assertThat(filterSentDrainLatch.await(5, TimeUnit.SECONDS)).isTrue();
    assertThat(proxyCall.isReady()).isTrue();

    // Verify the data plane call has started
    assertThat(dataPlaneCallStartedLatch.await(5, TimeUnit.SECONDS)).isTrue();
    StreamObserver<String> dataPlaneResponseObserver = dataPlaneResponseObserverRef.get();
    assertThat(dataPlaneResponseObserver).isNotNull();

    // Upstream server sends response headers, response message, and closes call during drain
    dataPlaneResponseObserver.onNext("Response Message During Drain");
    dataPlaneResponseObserver.onCompleted();

    // Verify app listener has NOT received headers, messages, or close yet because the drain
    // is active
    assertThat(appReceivedHeaders.get()).isNull();
    assertThat(appReceivedMessages).isEmpty();
    assertThat(appReceivedStatus.get()).isNull();

    // Now let sidecar complete the drain
    StreamObserver<ProcessingResponse> extProcRespObserver = extProcResponseObserverRef.get();
    assertThat(extProcRespObserver).isNotNull();
    synchronized (extProcRespObserver) {
      extProcRespObserver.onNext(ProcessingResponse.newBuilder()
          .setResponseBody(BodyResponse.newBuilder()
              .setResponse(CommonResponse.newBuilder()
                  .setBodyMutation(BodyMutation.newBuilder()
                      .setStreamedResponse(StreamedBodyResponse.newBuilder()
                          .setDrainComplete(true)
                          .build())
                      .build())
                  .build())
              .build())
          .build());
    }

    // Wait for the call to close on application side and ext_proc stream to be half-closed
    assertThat(appCloseLatch.await(5, TimeUnit.SECONDS)).isTrue();
    assertThat(drainCompletedLatch.await(5, TimeUnit.SECONDS)).isTrue();

    // Verify the delivery order: response headers, upstream response, and close status/trailers
    assertThat(appReceivedHeaders.get()).isNotNull();
    assertThat(appReceivedMessages).containsExactly("Response Message During Drain");
    assertThat(appReceivedStatus.get().isOk()).isTrue();
    assertThat(appReceivedTrailers.get()).isNotNull();

    proxyCall.cancel("Cleanup", null);
    channelManager.close();
  }

  @Test
  @SuppressWarnings("unchecked")
  public void drainingStartsAfterResponseHeaders_whenUpstreamResponds_thenBufferedAndDelivered()
      throws Exception {
    ExternalProcessor proto = ExternalProcessor.newBuilder()
        .setGrpcService(GrpcService.newBuilder()
            .setGoogleGrpc(GrpcService.GoogleGrpc.newBuilder()
                .setTargetUri("in-process:///" + extProcServerName)
                .addChannelCredentialsPlugin(Any.newBuilder()
                    .setTypeUrl("type.googleapis.com/envoy.extensions.grpc_service." 
                + "channel_credentials.insecure.v3.InsecureCredentials")
                    .build())
                .build())
            .build())
        .setProcessingMode(ProcessingMode.newBuilder()
            .setResponseBodyMode(ProcessingMode.BodySendMode.GRPC)
            .setResponseHeaderMode(ProcessingMode.HeaderSendMode.SEND)
            .setResponseTrailerMode(ProcessingMode.HeaderSendMode.SEND)
            .build())
        .build();
    ConfigOrError<ExternalProcessorFilterConfig> configOrError =
        provider.parseFilterConfig(Any.pack(proto), filterContext);
    assertThat(configOrError.errorDetail).isNull();
    ExternalProcessorFilterConfig filterConfig = configOrError.config;

    final CountDownLatch reqHeadersLatch = new CountDownLatch(1);
    final CountDownLatch respHeadersLatch = new CountDownLatch(1);
    final CountDownLatch m2ReceivedLatch = new CountDownLatch(1);
    final CountDownLatch respBody1Latch = new CountDownLatch(1);
    final CountDownLatch respBody2Latch = new CountDownLatch(1);
    final CountDownLatch m3SentLatch = new CountDownLatch(1);
    final CountDownLatch drainCompletedLatch = new CountDownLatch(1);
    final CountDownLatch filterSentDrainLatch = new CountDownLatch(1);
    final AtomicReference<StreamObserver<ProcessingResponse>> extProcResponseObserverRef =
        new AtomicReference<>();

    // External Processor Server
    ExternalProcessorGrpc.ExternalProcessorImplBase extProcImpl =
        new ExternalProcessorGrpc.ExternalProcessorImplBase() {
          @Override
          @SuppressWarnings("unchecked")
          public StreamObserver<ProcessingRequest> process(
              final StreamObserver<ProcessingResponse> responseObserver) {
            extProcResponseObserverRef.set(responseObserver);
            ((ServerCallStreamObserver<ProcessingResponse>) responseObserver).request(100);
            return new StreamObserver<ProcessingRequest>() {
              @Override
              public void onNext(ProcessingRequest request) {
                if (request.hasRequestHeaders()) {
                  synchronized (responseObserver) {
                    responseObserver.onNext(ProcessingResponse.newBuilder()
                        .setRequestHeaders(HeadersResponse.newBuilder().build())
                        .build());
                  }
                  reqHeadersLatch.countDown();
                } else if (request.hasResponseHeaders()) {
                  synchronized (responseObserver) {
                    responseObserver.onNext(ProcessingResponse.newBuilder()
                        .setResponseHeaders(HeadersResponse.newBuilder().build())
                        .build());
                  }
                  respHeadersLatch.countDown();
                } else if (request.hasResponseBody()) {
                  if (request.getResponseBody().getDrainComplete()) {
                    filterSentDrainLatch.countDown();
                  } else {
                    String msgStr = request.getResponseBody().getBody().toStringUtf8();
                    if ("Original Message 1".equals(msgStr)) {
                      new Thread(() -> {
                        try {
                          // Wait until M2 is received by sidecar so both M1 and M2 are in flight
                          if (m2ReceivedLatch.await(5, TimeUnit.SECONDS)) {
                            synchronized (responseObserver) {
                              responseObserver.onNext(ProcessingResponse.newBuilder()
                                  .setResponseBody(BodyResponse.newBuilder()
                                      .setResponse(CommonResponse.newBuilder()
                                          .setBodyMutation(BodyMutation.newBuilder()
                                              .setStreamedResponse(StreamedBodyResponse.newBuilder()
                                                  .setBody(ByteString.copyFromUtf8(
                                                      "Mutated Message 1"))
                                                  .build())
                                              .build())
                                          .build())
                                      .build())
                                  .setRequestDrainResponses(true)
                                  .build());
                            }
                            respBody1Latch.countDown();
                          }
                        } catch (InterruptedException e) {
                          Thread.currentThread().interrupt();
                        }
                      }).start();
                    } else if ("Original Message 2".equals(msgStr)) {
                      m2ReceivedLatch.countDown();
                      new Thread(() -> {
                        try {
                          // Wait until M3 is sent by upstream concurrently during drain
                          if (m3SentLatch.await(5, TimeUnit.SECONDS)) {
                            synchronized (responseObserver) {
                              responseObserver.onNext(ProcessingResponse.newBuilder()
                                  .setResponseBody(BodyResponse.newBuilder()
                                      .setResponse(CommonResponse.newBuilder()
                                          .setBodyMutation(BodyMutation.newBuilder()
                                              .setStreamedResponse(StreamedBodyResponse.newBuilder()
                                                  .setBody(ByteString.copyFromUtf8(
                                                      "Mutated Message 2"))
                                                  .build())
                                              .build())
                                          .build())
                                      .build())
                                  .build());
                            }
                            respBody2Latch.countDown();
                          }
                        } catch (InterruptedException e) {
                          Thread.currentThread().interrupt();
                        }
                      }).start();
                    }
                  }
                }
              }
    
              @Override
              public void onError(Throwable t) {}
    
              @Override
              public void onCompleted() {
                synchronized (responseObserver) {
                  responseObserver.onCompleted();
                }
                drainCompletedLatch.countDown();
              }
            };
          }
        };

    grpcCleanup.register(InProcessServerBuilder.forName(extProcServerName)
        .addService(extProcImpl)
        .directExecutor()
        .build().start());

    CachedChannelManager channelManager = new CachedChannelManager(config -> {
      return grpcCleanup.register(
          InProcessChannelBuilder.forName(extProcServerName).directExecutor().build());
    });

    ExternalProcessorClientInterceptor interceptor = new ExternalProcessorClientInterceptor(
        filterConfig, channelManager, scheduler, FAKE_CONTEXT);

    final AtomicReference<StreamObserver<String>> dataPlaneResponseObserverRef =
        new AtomicReference<>();
    final CountDownLatch dataPlaneCallStartedLatch = new CountDownLatch(1);
    dataPlaneServiceRegistry.addService(ServerServiceDefinition.builder("test.TestService")
        .addMethod(METHOD_BIDI_STREAMING, ServerCalls.asyncBidiStreamingCall(
            new ServerCalls.BidiStreamingMethod<String, String>() {
              @Override
              public StreamObserver<String> invoke(StreamObserver<String> responseObserver) {
                dataPlaneResponseObserverRef.set(responseObserver);
                dataPlaneCallStartedLatch.countDown();
                return new StreamObserver<String>() {
                  @Override
                  public void onNext(String value) {}

                  @Override
                  public void onError(Throwable t) {}

                  @Override
                  public void onCompleted() {}
                };
              }
            }))
        .build());

    ManagedChannel dataPlaneChannel = grpcCleanup.register(
        InProcessChannelBuilder.forName(dataPlaneServerName).directExecutor().build());

    final List<String> appReceivedMessages = new java.util.concurrent.CopyOnWriteArrayList<>();
    final AtomicReference<Metadata> appReceivedHeaders = new AtomicReference<>();
    final AtomicReference<Status> appReceivedStatus = new AtomicReference<>();
    final AtomicReference<Metadata> appReceivedTrailers = new AtomicReference<>();
    final CountDownLatch appCloseLatch = new CountDownLatch(1);
    final CountDownLatch mutatedMsg1ReceivedLatch = new CountDownLatch(1);
    final CountDownLatch mutatedMsg2ReceivedLatch = new CountDownLatch(1);
    
    ClientCall.Listener<String> appListener = new ClientCall.Listener<String>() {
      @Override
      public void onHeaders(Metadata headers) {
        appReceivedHeaders.set(headers);
      }

      @Override
      public void onMessage(String message) {
        appReceivedMessages.add(message);
        if ("Mutated Message 1".equals(message)) {
          mutatedMsg1ReceivedLatch.countDown();
        } else if ("Mutated Message 2".equals(message)) {
          mutatedMsg2ReceivedLatch.countDown();
        }
      }

      @Override
      public void onClose(Status status, Metadata trailers) {
        appReceivedStatus.set(status);
        appReceivedTrailers.set(trailers);
        appCloseLatch.countDown();
      }
    };

    CallOptions callOptions = DEFAULT_CALL_OPTIONS.withExecutor(MoreExecutors.directExecutor());
    ClientCall<String, String> proxyCall =
        interceptCall(interceptor, METHOD_BIDI_STREAMING, callOptions, dataPlaneChannel);
    proxyCall.start(appListener, new Metadata());

    // Request messages from server
    proxyCall.request(10);

    // Wait for the data plane call to start
    assertThat(dataPlaneCallStartedLatch.await(5, TimeUnit.SECONDS)).isTrue();
    StreamObserver<String> dataPlaneResponseObserver = dataPlaneResponseObserverRef.get();
    assertThat(dataPlaneResponseObserver).isNotNull();

    // 1. Upstream sends M1 (which triggers response headers and M1 body to sidecar)
    dataPlaneResponseObserver.onNext("Original Message 1");

    // Wait for sidecar to receive and respond to response headers
    assertThat(respHeadersLatch.await(5, TimeUnit.SECONDS)).isTrue();

    // 2. Upstream sends M2 (which triggers M2 body to sidecar)
    dataPlaneResponseObserver.onNext("Original Message 2");

    // Wait for app to receive Mutated Message 1 (meaning M1's response with request_drain=true
    // has been processed)
    assertThat(mutatedMsg1ReceivedLatch.await(5, TimeUnit.SECONDS)).isTrue();

    // Verify the stream is currently in DRAINING state and app has only received Mutated
    // Message 1 so far
    assertThat(appReceivedMessages).containsExactly("Mutated Message 1");
    assertThat(filterSentDrainLatch.await(5, TimeUnit.SECONDS)).isTrue();

    // 3. Upstream concurrently sends M3 and completes the call during draining
    dataPlaneResponseObserver.onNext("Original Message 3");
    dataPlaneResponseObserver.onCompleted();

    // Verify that M3 and close are not delivered to application yet because drain is still active
    assertThat(appReceivedMessages).containsExactly("Mutated Message 1");
    assertThat(appReceivedStatus.get()).isNull();

    // 4. Signal sidecar to send Mutated Message 2
    m3SentLatch.countDown();
    
    // Wait for sidecar to finish sending M2 and app to receive it
    assertThat(respBody2Latch.await(5, TimeUnit.SECONDS)).isTrue();
    assertThat(mutatedMsg2ReceivedLatch.await(5, TimeUnit.SECONDS)).isTrue();

    // Verify that Mutated Message 2 is delivered immediately to app upon arrival (even before
    // M3 is released)
    assertThat(appReceivedMessages).containsExactly("Mutated Message 1", "Mutated Message 2");

    // 5. Complete sidecar stream to finish the drain
    StreamObserver<ProcessingResponse> extProcRespObserver = extProcResponseObserverRef.get();
    assertThat(extProcRespObserver).isNotNull();
    synchronized (extProcRespObserver) {
      extProcRespObserver.onNext(ProcessingResponse.newBuilder()
          .setResponseBody(BodyResponse.newBuilder()
              .setResponse(CommonResponse.newBuilder()
                  .setBodyMutation(BodyMutation.newBuilder()
                      .setStreamedResponse(StreamedBodyResponse.newBuilder()
                          .setDrainComplete(true)
                          .build())
                      .build())
                  .build())
              .build())
          .build());
    }

    // Wait for the call to close on application side and ext_proc stream to be half-closed
    assertThat(appCloseLatch.await(5, TimeUnit.SECONDS)).isTrue();
    assertThat(drainCompletedLatch.await(5, TimeUnit.SECONDS)).isTrue();

    // Verify delivery order: mutated messages first, then bypass messages, and finally
    // status/trailers
    assertThat(appReceivedHeaders.get()).isNotNull();
    assertThat(appReceivedMessages).containsExactly(
        "Mutated Message 1", "Mutated Message 2", "Original Message 3"
    );
    assertThat(appReceivedStatus.get().isOk()).isTrue();
    assertThat(appReceivedTrailers.get()).isNotNull();
    
    proxyCall.cancel("Cleanup", null);
    channelManager.close();
  }

  @Test
  @SuppressWarnings("unchecked")
  public void drainIgnored_whenRequestEosSent() throws Exception {
    ExternalProcessor proto = ExternalProcessor.newBuilder()
        .setGrpcService(GrpcService.newBuilder()
            .setGoogleGrpc(GrpcService.GoogleGrpc.newBuilder()
                .setTargetUri("in-process:///" + extProcServerName)
                .addChannelCredentialsPlugin(Any.newBuilder()
                    .setTypeUrl("type.googleapis.com/envoy.extensions.grpc_service." 
                + "channel_credentials.insecure.v3.InsecureCredentials")
                    .build())
                .build())
            .build())
        .setProcessingMode(ProcessingMode.newBuilder()
            .setRequestBodyMode(ProcessingMode.BodySendMode.GRPC)
            .setResponseHeaderMode(ProcessingMode.HeaderSendMode.SEND)
            .setResponseTrailerMode(ProcessingMode.HeaderSendMode.SEND)
            .build())
        .build();
    ConfigOrError<ExternalProcessorFilterConfig> configOrError =
        provider.parseFilterConfig(Any.pack(proto), filterContext);
    assertThat(configOrError.errorDetail).isNull();
    ExternalProcessorFilterConfig filterConfig = configOrError.config;

    final CountDownLatch filterSentDrainLatch = new CountDownLatch(1);
    final CountDownLatch reqEosReceivedLatch = new CountDownLatch(1);
    final AtomicReference<StreamObserver<ProcessingResponse>> extProcResponseObserverRef =
        new AtomicReference<>();

    // External Processor Server
    ExternalProcessorGrpc.ExternalProcessorImplBase extProcImpl =
        new ExternalProcessorGrpc.ExternalProcessorImplBase() {
          @Override
          @SuppressWarnings("unchecked")
          public StreamObserver<ProcessingRequest> process(
              final StreamObserver<ProcessingResponse> responseObserver) {
            extProcResponseObserverRef.set(responseObserver);
            ((ServerCallStreamObserver<ProcessingResponse>) responseObserver).request(100);
            return new StreamObserver<ProcessingRequest>() {
              @Override
              public void onNext(ProcessingRequest request) {
                if (request.hasRequestHeaders()) {
                  synchronized (responseObserver) {
                    responseObserver.onNext(ProcessingResponse.newBuilder()
                        .setRequestHeaders(HeadersResponse.newBuilder().build())
                        .build());
                  }
                } else if (request.hasRequestBody()) {
                  if (request.getRequestBody().getEndOfStreamWithoutMessage()
                      || request.getRequestBody().getEndOfStream()) {
                    reqEosReceivedLatch.countDown();
                  } else if (request.getRequestBody().getDrainComplete()) {
                    filterSentDrainLatch.countDown();
                  } else {
                    synchronized (responseObserver) {
                      responseObserver.onNext(ProcessingResponse.newBuilder()
                          .setRequestBody(BodyResponse.newBuilder()
                              .setResponse(CommonResponse.newBuilder()
                                  .setBodyMutation(BodyMutation.newBuilder()
                                      .setStreamedResponse(StreamedBodyResponse.newBuilder()
                                          .setBody(request.getRequestBody().getBody())
                                          .build())
                                      .build())
                                  .build())
                              .build())
                          .build());
                    }
                  }
                }
              }

              @Override
              public void onError(Throwable t) {}

              @Override
              public void onCompleted() {}
            };
          }
        };

    grpcCleanup.register(InProcessServerBuilder.forName(extProcServerName)
        .addService(extProcImpl)
        .directExecutor()
        .build().start());

    CachedChannelManager channelManager = new CachedChannelManager(config -> {
      return grpcCleanup.register(
          InProcessChannelBuilder.forName(extProcServerName).directExecutor().build());
    });

    ExternalProcessorClientInterceptor interceptor = new ExternalProcessorClientInterceptor(
        filterConfig, channelManager, scheduler, FAKE_CONTEXT);

    final CountDownLatch dataPlaneCallStartedLatch = new CountDownLatch(1);
    dataPlaneServiceRegistry.addService(ServerServiceDefinition.builder("test.TestService")
        .addMethod(METHOD_CLIENT_STREAMING, ServerCalls.asyncClientStreamingCall(
            new ServerCalls.ClientStreamingMethod<String, String>() {
              @Override
              public StreamObserver<String> invoke(StreamObserver<String> responseObserver) {
                dataPlaneCallStartedLatch.countDown();
                return new StreamObserver<String>() {
                  @Override
                  public void onNext(String value) {}

                  @Override
                  public void onError(Throwable t) {}

                  @Override
                  public void onCompleted() {
                    responseObserver.onNext("Direct Response");
                    responseObserver.onCompleted();
                  }
                };
              }
            }))
        .build());

    ManagedChannel dataPlaneChannel = grpcCleanup.register(
        InProcessChannelBuilder.forName(dataPlaneServerName).directExecutor().build());

    final AtomicReference<String> appReceivedMessage = new AtomicReference<>();
    final CountDownLatch appLatch = new CountDownLatch(1);
    ClientCall.Listener<String> appListener = new ClientCall.Listener<String>() {
      @Override
      public void onMessage(String message) {
        appReceivedMessage.set(message);
      }

      @Override
      public void onClose(Status status, Metadata trailers) {
        appLatch.countDown();
      }
    };

    CallOptions callOptions = DEFAULT_CALL_OPTIONS.withExecutor(MoreExecutors.directExecutor());
    ClientCall<String, String> proxyCall =
        interceptCall(interceptor, METHOD_CLIENT_STREAMING, callOptions, dataPlaneChannel);
    proxyCall.start(appListener, new Metadata());

    // Send request headers by requesting message (starts call)
    proxyCall.request(1);

    // Wait for the data plane call to start
    assertThat(dataPlaneCallStartedLatch.await(5, TimeUnit.SECONDS)).isTrue();

    // Send app message and half-close (sends EOS)
    proxyCall.sendMessage("App Message");
    proxyCall.halfClose();

    // Wait for mock server to receive EOS
    assertThat(reqEosReceivedLatch.await(5, TimeUnit.SECONDS)).isTrue();

    // Now, mock server sends drain request AFTER EOS was already sent by client
    StreamObserver<ProcessingResponse> extProcRespObserver = extProcResponseObserverRef.get();
    assertThat(extProcRespObserver).isNotNull();
    synchronized (extProcRespObserver) {
      extProcRespObserver.onNext(ProcessingResponse.newBuilder()
          .setRequestDrainRequests(true)
          .build());
    }

    // Verify that filter does NOT send drain_complete (latch should timeout)
    assertThat(filterSentDrainLatch.await(2, TimeUnit.SECONDS)).isFalse();

    // Complete the call
    synchronized (extProcRespObserver) {
      extProcRespObserver.onCompleted();
    }

    assertThat(appLatch.await(5, TimeUnit.SECONDS)).isTrue();
    assertThat(appReceivedMessage.get()).isEqualTo("Direct Response");

    proxyCall.cancel("Cleanup", null);
    channelManager.close();
  }

  @Test
  @SuppressWarnings("unchecked")
  public void drainIgnored_whenResponseTrailersSent() throws Exception {
    ExternalProcessor proto = ExternalProcessor.newBuilder()
        .setGrpcService(GrpcService.newBuilder()
            .setGoogleGrpc(GrpcService.GoogleGrpc.newBuilder()
                .setTargetUri("in-process:///" + extProcServerName)
                .addChannelCredentialsPlugin(Any.newBuilder()
                    .setTypeUrl("type.googleapis.com/envoy.extensions.grpc_service." 
                + "channel_credentials.insecure.v3.InsecureCredentials")
                    .build())
                .build())
            .build())
        .setProcessingMode(ProcessingMode.newBuilder()
            .setRequestBodyMode(ProcessingMode.BodySendMode.GRPC)
            .setResponseBodyMode(ProcessingMode.BodySendMode.GRPC)
            .setResponseHeaderMode(ProcessingMode.HeaderSendMode.SEND)
            .setResponseTrailerMode(ProcessingMode.HeaderSendMode.SEND)
            .build())
        .build();
    ConfigOrError<ExternalProcessorFilterConfig> configOrError =
        provider.parseFilterConfig(Any.pack(proto), filterContext);
    assertThat(configOrError.errorDetail).isNull();
    ExternalProcessorFilterConfig filterConfig = configOrError.config;

    final CountDownLatch filterSentDrainLatch = new CountDownLatch(1);
    final CountDownLatch trailersReceivedLatch = new CountDownLatch(1);
    final AtomicReference<StreamObserver<ProcessingResponse>> extProcResponseObserverRef =
        new AtomicReference<>();

    // External Processor Server
    ExternalProcessorGrpc.ExternalProcessorImplBase extProcImpl =
        new ExternalProcessorGrpc.ExternalProcessorImplBase() {
          @Override
          @SuppressWarnings("unchecked")
          public StreamObserver<ProcessingRequest> process(
              final StreamObserver<ProcessingResponse> responseObserver) {
            extProcResponseObserverRef.set(responseObserver);
            ((ServerCallStreamObserver<ProcessingResponse>) responseObserver).request(100);
            return new StreamObserver<ProcessingRequest>() {
              @Override
              public void onNext(ProcessingRequest request) {
                if (request.hasRequestHeaders()) {
                  synchronized (responseObserver) {
                    responseObserver.onNext(ProcessingResponse.newBuilder()
                        .setRequestHeaders(HeadersResponse.newBuilder().build())
                        .build());
                  }
                } else if (request.hasResponseHeaders()) {
                  synchronized (responseObserver) {
                    responseObserver.onNext(ProcessingResponse.newBuilder()
                        .setResponseHeaders(HeadersResponse.newBuilder().build())
                        .build());
                  }
                } else if (request.hasResponseTrailers()) {
                  trailersReceivedLatch.countDown();
                } else if (request.hasResponseBody()) {
                  if (request.getResponseBody().getDrainComplete()) {
                    filterSentDrainLatch.countDown();
                  } else {
                    synchronized (responseObserver) {
                      responseObserver.onNext(ProcessingResponse.newBuilder()
                          .setResponseBody(BodyResponse.newBuilder()
                              .setResponse(CommonResponse.newBuilder()
                                  .setBodyMutation(BodyMutation.newBuilder()
                                      .setStreamedResponse(StreamedBodyResponse.newBuilder()
                                          .setBody(request.getResponseBody().getBody())
                                          .build())
                                      .build())
                                  .build())
                              .build())
                          .build());
                    }
                  }
                }
              }

              @Override
              public void onError(Throwable t) {}

              @Override
              public void onCompleted() {}
            };
          }
        };

    grpcCleanup.register(InProcessServerBuilder.forName(extProcServerName)
        .addService(extProcImpl)
        .directExecutor()
        .build().start());

    CachedChannelManager channelManager = new CachedChannelManager(config -> {
      return grpcCleanup.register(
          InProcessChannelBuilder.forName(extProcServerName).directExecutor().build());
    });

    ExternalProcessorClientInterceptor interceptor = new ExternalProcessorClientInterceptor(
        filterConfig, channelManager, scheduler, FAKE_CONTEXT);

    final CountDownLatch dataPlaneCallStartedLatch = new CountDownLatch(1);
    final AtomicReference<StreamObserver<String>> dataPlaneResponseObserverRef =
        new AtomicReference<>();
    dataPlaneServiceRegistry.addService(ServerServiceDefinition.builder("test.TestService")
        .addMethod(METHOD_BIDI_STREAMING, ServerCalls.asyncBidiStreamingCall(
            new ServerCalls.BidiStreamingMethod<String, String>() {
              @Override
              public StreamObserver<String> invoke(StreamObserver<String> responseObserver) {
                dataPlaneResponseObserverRef.set(responseObserver);
                dataPlaneCallStartedLatch.countDown();
                return new StreamObserver<String>() {
                  @Override
                  public void onNext(String value) {}

                  @Override
                  public void onError(Throwable t) {}

                  @Override
                  public void onCompleted() {}
                };
              }
            }))
        .build());

    ManagedChannel dataPlaneChannel = grpcCleanup.register(
        InProcessChannelBuilder.forName(dataPlaneServerName).directExecutor().build());

    final List<String> appReceivedMessages = new java.util.concurrent.CopyOnWriteArrayList<>();
    final CountDownLatch appCloseLatch = new CountDownLatch(1);
    ClientCall.Listener<String> appListener = new ClientCall.Listener<String>() {
      @Override
      public void onHeaders(Metadata headers) {}

      @Override
      public void onMessage(String message) {
        appReceivedMessages.add(message);
      }

      @Override
      public void onClose(Status status, Metadata trailers) {
        appCloseLatch.countDown();
      }
    };

    CallOptions callOptions = DEFAULT_CALL_OPTIONS.withExecutor(MoreExecutors.directExecutor());
    ClientCall<String, String> proxyCall =
        interceptCall(interceptor, METHOD_BIDI_STREAMING, callOptions, dataPlaneChannel);
    proxyCall.start(appListener, new Metadata());

    proxyCall.request(10);

    // Wait for the data plane call to start
    assertThat(dataPlaneCallStartedLatch.await(5, TimeUnit.SECONDS)).isTrue();
    StreamObserver<String> dataPlaneResponseObserver = dataPlaneResponseObserverRef.get();
    assertThat(dataPlaneResponseObserver).isNotNull();

    // Upstream server sends response and closes call (sends trailers)
    dataPlaneResponseObserver.onNext("Response Message");
    dataPlaneResponseObserver.onCompleted();

    // Wait for mock ext_proc to receive and process response trailers
    assertThat(trailersReceivedLatch.await(5, TimeUnit.SECONDS)).isTrue();

    // Now, mock server sends drain request AFTER trailers were already sent/processed
    StreamObserver<ProcessingResponse> extProcRespObserver = extProcResponseObserverRef.get();
    assertThat(extProcRespObserver).isNotNull();
    synchronized (extProcRespObserver) {
      extProcRespObserver.onNext(ProcessingResponse.newBuilder()
          .setRequestDrainResponses(true)
          .build());
    }

    // Verify that filter does NOT send drain_complete (latch should timeout)
    assertThat(filterSentDrainLatch.await(2, TimeUnit.SECONDS)).isFalse();

    // Complete the call
    synchronized (extProcRespObserver) {
      extProcRespObserver.onNext(ProcessingResponse.newBuilder()
          .setResponseTrailers(TrailersResponse.newBuilder().build())
          .build());
      extProcRespObserver.onCompleted();
    }

    assertThat(appCloseLatch.await(5, TimeUnit.SECONDS)).isTrue();
    assertThat(appReceivedMessages).containsExactly("Response Message");

    proxyCall.cancel("Cleanup", null);
    channelManager.close();
  }

  @Test
  @SuppressWarnings("unchecked")
  public void drainRequestsIgnored_whenRequestBodyModeNone() throws Exception {
    ExternalProcessor proto = ExternalProcessor.newBuilder()
        .setGrpcService(GrpcService.newBuilder()
            .setGoogleGrpc(GrpcService.GoogleGrpc.newBuilder()
                .setTargetUri("in-process:///" + extProcServerName)
                .addChannelCredentialsPlugin(Any.newBuilder()
                    .setTypeUrl("type.googleapis.com/envoy.extensions.grpc_service."
                        + "channel_credentials.insecure.v3.InsecureCredentials")
                    .build())
                .build())
            .build())
        .setProcessingMode(ProcessingMode.newBuilder()
            .setRequestBodyMode(ProcessingMode.BodySendMode.NONE)
            .build())
        .build();
    ConfigOrError<ExternalProcessorFilterConfig> configOrError =
        provider.parseFilterConfig(Any.pack(proto), filterContext);
    assertThat(configOrError.errorDetail).isNull();
    ExternalProcessorFilterConfig filterConfig = configOrError.config;

    final CountDownLatch headersRespondedLatch = new CountDownLatch(1);
    final CountDownLatch filterSentDrainLatch = new CountDownLatch(1);
    ExternalProcessorGrpc.ExternalProcessorImplBase extProcImpl =
        new ExternalProcessorGrpc.ExternalProcessorImplBase() {
          @Override
          @SuppressWarnings("unchecked")
          public StreamObserver<ProcessingRequest> process(
              final StreamObserver<ProcessingResponse> responseObserver) {
            ((ServerCallStreamObserver<ProcessingResponse>) responseObserver).request(100);
            return new StreamObserver<ProcessingRequest>() {
              @Override
              public void onNext(ProcessingRequest request) {
                if (request.hasRequestHeaders()) {
                  responseObserver.onNext(ProcessingResponse.newBuilder()
                      .setRequestHeaders(HeadersResponse.newBuilder().build())
                      .setRequestDrainRequests(true)
                      .build());
                  headersRespondedLatch.countDown();
                } else if (request.hasRequestBody()
                    && request.getRequestBody().getDrainComplete()) {
                  filterSentDrainLatch.countDown();
                }
              }

              @Override
              public void onError(Throwable t) {}

              @Override
              public void onCompleted() {}
            };
          }
        };

    grpcCleanup.register(InProcessServerBuilder.forName(extProcServerName)
        .addService(extProcImpl)
        .directExecutor()
        .build().start());

    CachedChannelManager channelManager = new CachedChannelManager(config -> {
      return grpcCleanup.register(
          InProcessChannelBuilder.forName(extProcServerName).directExecutor().build());
    });

    ExternalProcessorClientInterceptor interceptor = new ExternalProcessorClientInterceptor(
        filterConfig, channelManager, scheduler, FAKE_CONTEXT);

    dataPlaneServiceRegistry.addService(ServerServiceDefinition.builder("test.TestService")
        .addMethod(METHOD_CLIENT_STREAMING, ServerCalls.asyncClientStreamingCall(
            new ServerCalls.ClientStreamingMethod<String, String>() {
              @Override
              public StreamObserver<String> invoke(StreamObserver<String> responseObserver) {
                return new StreamObserver<String>() {
                  @Override
                  public void onNext(String value) {}

                  @Override
                  public void onError(Throwable t) {}

                  @Override
                  public void onCompleted() {
                    responseObserver.onNext("Direct Response");
                    responseObserver.onCompleted();
                  }
                };
              }
            }))
        .build());

    ManagedChannel dataPlaneChannel = grpcCleanup.register(
        InProcessChannelBuilder.forName(dataPlaneServerName).directExecutor().build());

    CallOptions callOptions = DEFAULT_CALL_OPTIONS.withExecutor(MoreExecutors.directExecutor());
    ClientCall<String, String> proxyCall =
        interceptCall(interceptor, METHOD_CLIENT_STREAMING, callOptions, dataPlaneChannel);
    proxyCall.start(new ClientCall.Listener<String>() {}, new Metadata());
    proxyCall.request(1);

    assertThat(headersRespondedLatch.await(5, TimeUnit.SECONDS)).isTrue();
    // Filter must NOT send request_body(drain_complete = true) when request_body_mode is NONE
    assertThat(filterSentDrainLatch.await(500, TimeUnit.MILLISECONDS)).isFalse();
    // Call must remain ready (not in requestDraining state)
    assertThat(proxyCall.isReady()).isTrue();

    proxyCall.cancel("Cleanup", null);
    channelManager.close();
  }

  @Test
  @SuppressWarnings("unchecked")
  public void drainResponsesIgnored_whenResponseBodyModeNone() throws Exception {
    ExternalProcessor proto = ExternalProcessor.newBuilder()
        .setGrpcService(GrpcService.newBuilder()
            .setGoogleGrpc(GrpcService.GoogleGrpc.newBuilder()
                .setTargetUri("in-process:///" + extProcServerName)
                .addChannelCredentialsPlugin(Any.newBuilder()
                    .setTypeUrl("type.googleapis.com/envoy.extensions.grpc_service."
                        + "channel_credentials.insecure.v3.InsecureCredentials")
                    .build())
                .build())
            .build())
        .setProcessingMode(ProcessingMode.newBuilder()
            .setResponseHeaderMode(ProcessingMode.HeaderSendMode.SEND)
            .setResponseBodyMode(ProcessingMode.BodySendMode.NONE)
            .setResponseTrailerMode(ProcessingMode.HeaderSendMode.SEND)
            .build())
        .build();
    ConfigOrError<ExternalProcessorFilterConfig> configOrError =
        provider.parseFilterConfig(Any.pack(proto), filterContext);
    assertThat(configOrError.errorDetail).isNull();
    ExternalProcessorFilterConfig filterConfig = configOrError.config;

    final CountDownLatch headersRespondedLatch = new CountDownLatch(1);
    final CountDownLatch responseHeadersReceivedLatch = new CountDownLatch(1);
    final CountDownLatch filterSentDrainLatch = new CountDownLatch(1);
    ExternalProcessorGrpc.ExternalProcessorImplBase extProcImpl =
        new ExternalProcessorGrpc.ExternalProcessorImplBase() {
          @Override
          @SuppressWarnings("unchecked")
          public StreamObserver<ProcessingRequest> process(
              final StreamObserver<ProcessingResponse> responseObserver) {
            ((ServerCallStreamObserver<ProcessingResponse>) responseObserver).request(100);
            return new StreamObserver<ProcessingRequest>() {
              @Override
              public void onNext(ProcessingRequest request) {
                if (request.hasRequestHeaders()) {
                  responseObserver.onNext(ProcessingResponse.newBuilder()
                      .setRequestHeaders(HeadersResponse.newBuilder().build())
                      .setRequestDrainResponses(true)
                      .build());
                  headersRespondedLatch.countDown();
                } else if (request.hasResponseHeaders()) {
                  responseHeadersReceivedLatch.countDown();
                  responseObserver.onNext(ProcessingResponse.newBuilder()
                      .setResponseHeaders(HeadersResponse.newBuilder().build())
                      .build());
                } else if (request.hasResponseBody()
                    && request.getResponseBody().getDrainComplete()) {
                  filterSentDrainLatch.countDown();
                }
              }

              @Override
              public void onError(Throwable t) {}

              @Override
              public void onCompleted() {}
            };
          }
        };

    grpcCleanup.register(InProcessServerBuilder.forName(extProcServerName)
        .addService(extProcImpl)
        .directExecutor()
        .build().start());

    CachedChannelManager channelManager = new CachedChannelManager(config -> {
      return grpcCleanup.register(
          InProcessChannelBuilder.forName(extProcServerName).directExecutor().build());
    });

    ExternalProcessorClientInterceptor interceptor = new ExternalProcessorClientInterceptor(
        filterConfig, channelManager, scheduler, FAKE_CONTEXT);

    final AtomicReference<StreamObserver<String>> dataPlaneResponseObserverRef =
        new AtomicReference<>();
    dataPlaneServiceRegistry.addService(ServerServiceDefinition.builder("test.TestService")
        .addMethod(METHOD_BIDI_STREAMING, ServerCalls.asyncBidiStreamingCall(
            new ServerCalls.BidiStreamingMethod<String, String>() {
              @Override
              public StreamObserver<String> invoke(StreamObserver<String> responseObserver) {
                dataPlaneResponseObserverRef.set(responseObserver);
                return new StreamObserver<String>() {
                  @Override
                  public void onNext(String value) {}

                  @Override
                  public void onError(Throwable t) {}

                  @Override
                  public void onCompleted() {}
                };
              }
            }))
        .build());

    ManagedChannel dataPlaneChannel = grpcCleanup.register(
        InProcessChannelBuilder.forName(dataPlaneServerName).directExecutor().build());

    CallOptions callOptions = DEFAULT_CALL_OPTIONS.withExecutor(MoreExecutors.directExecutor());
    ClientCall<String, String> proxyCall =
        interceptCall(interceptor, METHOD_BIDI_STREAMING, callOptions, dataPlaneChannel);
    proxyCall.start(new ClientCall.Listener<String>() {}, new Metadata());
    proxyCall.request(10);

    assertThat(headersRespondedLatch.await(5, TimeUnit.SECONDS)).isTrue();
    // Filter must NOT send response_body(drain_complete = true) when response_body_mode is NONE
    assertThat(filterSentDrainLatch.await(500, TimeUnit.MILLISECONDS)).isFalse();

    // Response headers from upstream should still be sent to ext_proc (not blocked by
    // responseDraining)
    dataPlaneResponseObserverRef.get().onNext("Response Message");
    assertThat(responseHeadersReceivedLatch.await(5, TimeUnit.SECONDS)).isTrue();

    proxyCall.cancel("Cleanup", null);
    channelManager.close();
  }

  @Test
  @SuppressWarnings("unchecked")
  public void failOpenDuringRequestDraining_deliversBufferedAndSubsequentRequests()
      throws Exception {
    ExternalProcessor proto = ExternalProcessor.newBuilder()
        .setGrpcService(GrpcService.newBuilder()
            .setGoogleGrpc(GrpcService.GoogleGrpc.newBuilder()
                .setTargetUri("in-process:///" + extProcServerName)
                .addChannelCredentialsPlugin(Any.newBuilder()
                    .setTypeUrl("type.googleapis.com/envoy.extensions.grpc_service."
                        + "channel_credentials.insecure.v3.InsecureCredentials")
                    .build())
                .build())
            .build())
        .setFailureModeAllow(true)
        .setProcessingMode(ProcessingMode.newBuilder()
            .setRequestBodyMode(ProcessingMode.BodySendMode.GRPC)
            .setResponseHeaderMode(ProcessingMode.HeaderSendMode.SEND)
            .setResponseTrailerMode(ProcessingMode.HeaderSendMode.SEND)
            .build())
        .build();
    ConfigOrError<ExternalProcessorFilterConfig> configOrError =
        provider.parseFilterConfig(Any.pack(proto), filterContext);
    assertThat(configOrError.errorDetail).isNull();
    ExternalProcessorFilterConfig filterConfig = configOrError.config;

    final AtomicReference<StreamObserver<ProcessingResponse>> extProcResponseObserverRef =
        new AtomicReference<>();
    final CountDownLatch filterSentDrainLatch = new CountDownLatch(1);
    ExternalProcessorGrpc.ExternalProcessorImplBase extProcImpl =
        new ExternalProcessorGrpc.ExternalProcessorImplBase() {
          @Override
          @SuppressWarnings("unchecked")
          public StreamObserver<ProcessingRequest> process(
              final StreamObserver<ProcessingResponse> responseObserver) {
            extProcResponseObserverRef.set(responseObserver);
            ((ServerCallStreamObserver<ProcessingResponse>) responseObserver).request(100);
            return new StreamObserver<ProcessingRequest>() {
              @Override
              public void onNext(ProcessingRequest request) {
                if (request.hasRequestHeaders()) {
                  responseObserver.onNext(ProcessingResponse.newBuilder()
                      .setRequestHeaders(HeadersResponse.newBuilder().build())
                      .setRequestDrainRequests(true)
                      .build());
                } else if (request.hasRequestBody()
                    && request.getRequestBody().getDrainComplete()) {
                  filterSentDrainLatch.countDown();
                }
              }

              @Override
              public void onError(Throwable t) {}

              @Override
              public void onCompleted() {}
            };
          }
        };

    grpcCleanup.register(InProcessServerBuilder.forName(extProcServerName)
        .addService(extProcImpl)
        .directExecutor()
        .build().start());

    CachedChannelManager channelManager = new CachedChannelManager(config -> {
      return grpcCleanup.register(
          InProcessChannelBuilder.forName(extProcServerName).directExecutor().build());
    });

    ExternalProcessorClientInterceptor interceptor = new ExternalProcessorClientInterceptor(
        filterConfig, channelManager, scheduler, FAKE_CONTEXT);

    final List<String> dataPlaneReceivedMessages =
        new java.util.concurrent.CopyOnWriteArrayList<>();
    final CountDownLatch dataPlaneLatch = new CountDownLatch(1);
    dataPlaneServiceRegistry.addService(ServerServiceDefinition.builder("test.TestService")
        .addMethod(METHOD_CLIENT_STREAMING, ServerCalls.asyncClientStreamingCall(
            new ServerCalls.ClientStreamingMethod<String, String>() {
              @Override
              public StreamObserver<String> invoke(StreamObserver<String> responseObserver) {
                return new StreamObserver<String>() {
                  @Override
                  public void onNext(String value) {
                    dataPlaneReceivedMessages.add(value);
                  }

                  @Override
                  public void onError(Throwable t) {}

                  @Override
                  public void onCompleted() {
                    responseObserver.onNext("Direct Response");
                    responseObserver.onCompleted();
                    dataPlaneLatch.countDown();
                  }
                };
              }
            }))
        .build());

    ManagedChannel dataPlaneChannel = grpcCleanup.register(
        InProcessChannelBuilder.forName(dataPlaneServerName).directExecutor().build());

    final AtomicReference<String> appReceivedMessage = new AtomicReference<>();
    final CountDownLatch appCloseLatch = new CountDownLatch(1);
    ClientCall.Listener<String> appListener = new ClientCall.Listener<String>() {
      @Override
      public void onMessage(String message) {
        appReceivedMessage.set(message);
      }

      @Override
      public void onClose(Status status, Metadata trailers) {
        appCloseLatch.countDown();
      }
    };

    CallOptions callOptions = DEFAULT_CALL_OPTIONS.withExecutor(MoreExecutors.directExecutor());
    ClientCall<String, String> proxyCall =
        interceptCall(interceptor, METHOD_CLIENT_STREAMING, callOptions, dataPlaneChannel);
    proxyCall.start(appListener, new Metadata());
    proxyCall.request(1);

    assertThat(filterSentDrainLatch.await(5, TimeUnit.SECONDS)).isTrue();
    assertThat(proxyCall.isReady()).isFalse();

    // Buffer a request message while request draining is active
    proxyCall.sendMessage("Message During Drain");
    assertThat(dataPlaneReceivedMessages).isEmpty();

    // Fail the ext_proc stream before drain_complete is echoed; filter enters fail-open mode
    extProcResponseObserverRef.get().onError(Status.UNAVAILABLE.asRuntimeException());

    assertThat(proxyCall.isReady()).isTrue();
    assertThat(dataPlaneReceivedMessages).containsExactly("Message During Drain");

    // Subsequent messages and halfClose pass through directly
    proxyCall.sendMessage("Message After FailOpen");
    proxyCall.halfClose();

    assertThat(dataPlaneLatch.await(5, TimeUnit.SECONDS)).isTrue();
    assertThat(dataPlaneReceivedMessages)
        .containsExactly("Message During Drain", "Message After FailOpen")
        .inOrder();
    assertThat(appCloseLatch.await(5, TimeUnit.SECONDS)).isTrue();
    assertThat(appReceivedMessage.get()).isEqualTo("Direct Response");

    proxyCall.cancel("Cleanup", null);
    channelManager.close();
  }

  @Test
  @SuppressWarnings("unchecked")
  public void failOpenDuringResponseDraining_deliversBufferedAndSubsequentResponses()
      throws Exception {
    ExternalProcessor proto = ExternalProcessor.newBuilder()
        .setGrpcService(GrpcService.newBuilder()
            .setGoogleGrpc(GrpcService.GoogleGrpc.newBuilder()
                .setTargetUri("in-process:///" + extProcServerName)
                .addChannelCredentialsPlugin(Any.newBuilder()
                    .setTypeUrl("type.googleapis.com/envoy.extensions.grpc_service."
                        + "channel_credentials.insecure.v3.InsecureCredentials")
                    .build())
                .build())
            .build())
        .setFailureModeAllow(true)
        .setProcessingMode(ProcessingMode.newBuilder()
            .setResponseHeaderMode(ProcessingMode.HeaderSendMode.SEND)
            .setResponseBodyMode(ProcessingMode.BodySendMode.GRPC)
            .setResponseTrailerMode(ProcessingMode.HeaderSendMode.SEND)
            .build())
        .build();
    ConfigOrError<ExternalProcessorFilterConfig> configOrError =
        provider.parseFilterConfig(Any.pack(proto), filterContext);
    assertThat(configOrError.errorDetail).isNull();
    ExternalProcessorFilterConfig filterConfig = configOrError.config;

    final AtomicReference<StreamObserver<ProcessingResponse>> extProcResponseObserverRef =
        new AtomicReference<>();
    final CountDownLatch filterSentDrainLatch = new CountDownLatch(1);
    ExternalProcessorGrpc.ExternalProcessorImplBase extProcImpl =
        new ExternalProcessorGrpc.ExternalProcessorImplBase() {
          @Override
          @SuppressWarnings("unchecked")
          public StreamObserver<ProcessingRequest> process(
              final StreamObserver<ProcessingResponse> responseObserver) {
            extProcResponseObserverRef.set(responseObserver);
            ((ServerCallStreamObserver<ProcessingResponse>) responseObserver).request(100);
            return new StreamObserver<ProcessingRequest>() {
              @Override
              public void onNext(ProcessingRequest request) {
                if (request.hasRequestHeaders()) {
                  responseObserver.onNext(ProcessingResponse.newBuilder()
                      .setRequestHeaders(HeadersResponse.newBuilder().build())
                      .setRequestDrainResponses(true)
                      .build());
                } else if (request.hasResponseBody()
                    && request.getResponseBody().getDrainComplete()) {
                  filterSentDrainLatch.countDown();
                }
              }

              @Override
              public void onError(Throwable t) {}

              @Override
              public void onCompleted() {}
            };
          }
        };

    grpcCleanup.register(InProcessServerBuilder.forName(extProcServerName)
        .addService(extProcImpl)
        .directExecutor()
        .build().start());

    CachedChannelManager channelManager = new CachedChannelManager(config -> {
      return grpcCleanup.register(
          InProcessChannelBuilder.forName(extProcServerName).directExecutor().build());
    });

    ExternalProcessorClientInterceptor interceptor = new ExternalProcessorClientInterceptor(
        filterConfig, channelManager, scheduler, FAKE_CONTEXT);

    final AtomicReference<StreamObserver<String>> dataPlaneResponseObserverRef =
        new AtomicReference<>();
    final CountDownLatch dataPlaneCallStartedLatch = new CountDownLatch(1);
    dataPlaneServiceRegistry.addService(ServerServiceDefinition.builder("test.TestService")
        .addMethod(METHOD_BIDI_STREAMING, ServerCalls.asyncBidiStreamingCall(
            new ServerCalls.BidiStreamingMethod<String, String>() {
              @Override
              public StreamObserver<String> invoke(StreamObserver<String> responseObserver) {
                dataPlaneResponseObserverRef.set(responseObserver);
                dataPlaneCallStartedLatch.countDown();
                return new StreamObserver<String>() {
                  @Override
                  public void onNext(String value) {}

                  @Override
                  public void onError(Throwable t) {}

                  @Override
                  public void onCompleted() {}
                };
              }
            }))
        .build());

    ManagedChannel dataPlaneChannel = grpcCleanup.register(
        InProcessChannelBuilder.forName(dataPlaneServerName).directExecutor().build());

    final AtomicReference<Metadata> appReceivedHeaders = new AtomicReference<>();
    final List<String> appReceivedMessages = new java.util.concurrent.CopyOnWriteArrayList<>();
    final AtomicReference<Status> appReceivedStatus = new AtomicReference<>();
    final CountDownLatch appCloseLatch = new CountDownLatch(1);
    ClientCall.Listener<String> appListener = new ClientCall.Listener<String>() {
      @Override
      public void onHeaders(Metadata headers) {
        appReceivedHeaders.set(headers);
      }

      @Override
      public void onMessage(String message) {
        appReceivedMessages.add(message);
      }

      @Override
      public void onClose(Status status, Metadata trailers) {
        appReceivedStatus.set(status);
        appCloseLatch.countDown();
      }
    };

    CallOptions callOptions = DEFAULT_CALL_OPTIONS.withExecutor(MoreExecutors.directExecutor());
    ClientCall<String, String> proxyCall =
        interceptCall(interceptor, METHOD_BIDI_STREAMING, callOptions, dataPlaneChannel);
    proxyCall.start(appListener, new Metadata());
    proxyCall.request(10);

    assertThat(filterSentDrainLatch.await(5, TimeUnit.SECONDS)).isTrue();
    assertThat(dataPlaneCallStartedLatch.await(5, TimeUnit.SECONDS)).isTrue();

    // Fail the ext_proc stream while responseDraining is active (before response headers arrive)
    extProcResponseObserverRef.get().onError(Status.UNAVAILABLE.asRuntimeException());

    // Upstream sends response headers, messages, and trailers after fail-open
    dataPlaneResponseObserverRef.get().onNext("Response After FailOpen 1");
    dataPlaneResponseObserverRef.get().onNext("Response After FailOpen 2");
    dataPlaneResponseObserverRef.get().onCompleted();

    assertThat(appCloseLatch.await(5, TimeUnit.SECONDS)).isTrue();
    assertThat(appReceivedHeaders.get()).isNotNull();
    assertThat(appReceivedMessages)
        .containsExactly("Response After FailOpen 1", "Response After FailOpen 2")
        .inOrder();
    assertThat(appReceivedStatus.get().isOk()).isTrue();

    proxyCall.cancel("Cleanup", null);
    channelManager.close();
  }

  @Test
  @SuppressWarnings("unchecked")
  public void drainingAfterResponseHeaders_whenResponseTrailersSkip_defersCloseUntilDrainCompletes()
      throws Exception {
    ExternalProcessor proto = ExternalProcessor.newBuilder()
        .setGrpcService(GrpcService.newBuilder()
            .setGoogleGrpc(GrpcService.GoogleGrpc.newBuilder()
                .setTargetUri("in-process:///" + extProcServerName)
                .addChannelCredentialsPlugin(Any.newBuilder()
                    .setTypeUrl("type.googleapis.com/envoy.extensions.grpc_service."
                        + "channel_credentials.insecure.v3.InsecureCredentials")
                    .build())
                .build())
            .build())
        .setProcessingMode(ProcessingMode.newBuilder()
            .setResponseHeaderMode(ProcessingMode.HeaderSendMode.SEND)
            .setResponseBodyMode(ProcessingMode.BodySendMode.GRPC)
            .setResponseTrailerMode(ProcessingMode.HeaderSendMode.SEND)
            .build())
        .build();
    ConfigOrError<ExternalProcessorFilterConfig> configOrError =
        provider.parseFilterConfig(Any.pack(proto), filterContext);
    assertThat(configOrError.errorDetail).isNull();
    ExternalProcessorFilterConfig filterConfig = new ExternalProcessorFilterConfig(
        proto.toBuilder()
            .setProcessingMode(proto.getProcessingMode().toBuilder()
                .setResponseTrailerMode(ProcessingMode.HeaderSendMode.SKIP)
                .build())
            .build(),
        configOrError.config.getGrpcServiceConfig(),
        java.util.Optional.empty(),
        java.util.Optional.empty());

    final AtomicReference<StreamObserver<ProcessingResponse>> extProcResponseObserverRef =
        new AtomicReference<>();
    final CountDownLatch filterSentDrainLatch = new CountDownLatch(1);
    final CountDownLatch extProcStreamCompletedLatch = new CountDownLatch(1);

    ExternalProcessorGrpc.ExternalProcessorImplBase extProcImpl =
        new ExternalProcessorGrpc.ExternalProcessorImplBase() {
          @Override
          public StreamObserver<ProcessingRequest> process(
              final StreamObserver<ProcessingResponse> responseObserver) {
            extProcResponseObserverRef.set(responseObserver);
            ((ServerCallStreamObserver<ProcessingResponse>) responseObserver).request(100);
            return new StreamObserver<ProcessingRequest>() {
              @Override
              public void onNext(ProcessingRequest request) {
                if (request.hasRequestHeaders()) {
                  responseObserver.onNext(ProcessingResponse.newBuilder()
                      .setRequestHeaders(HeadersResponse.newBuilder().build())
                      .build());
                } else if (request.hasResponseHeaders()) {
                  responseObserver.onNext(ProcessingResponse.newBuilder()
                      .setResponseHeaders(HeadersResponse.newBuilder().build())
                      .setRequestDrainResponses(true)
                      .build());
                } else if (request.hasResponseBody()
                    && request.getResponseBody().getDrainComplete()) {
                  filterSentDrainLatch.countDown();
                }
              }

              @Override
              public void onError(Throwable t) {}

              @Override
              public void onCompleted() {
                responseObserver.onCompleted();
                extProcStreamCompletedLatch.countDown();
              }
            };
          }
        };
    grpcCleanup.register(InProcessServerBuilder.forName(extProcServerName)
        .addService(extProcImpl)
        .directExecutor()
        .build().start());

    CachedChannelManager channelManager = new CachedChannelManager(config ->
        grpcCleanup.register(
            InProcessChannelBuilder.forName(extProcServerName).directExecutor().build()));

    ExternalProcessorClientInterceptor interceptor = new ExternalProcessorClientInterceptor(
        filterConfig, channelManager, scheduler, FAKE_CONTEXT);

    final AtomicReference<ServerCall<String, String>> serverCallRef = new AtomicReference<>();
    final CountDownLatch dataPlaneCallStartedLatch = new CountDownLatch(1);
    dataPlaneServiceRegistry.addService(ServerServiceDefinition.builder("test.TestService")
        .addMethod(METHOD_BIDI_STREAMING,
            new io.grpc.ServerCallHandler<String, String>() {
              @Override
              public ServerCall.Listener<String> startCall(
                  ServerCall<String, String> call, Metadata headers) {
                serverCallRef.set(call);
                call.request(10);
                dataPlaneCallStartedLatch.countDown();
                return new ServerCall.Listener<String>() {};
              }
            })
        .build());

    ManagedChannel dataPlaneChannel = grpcCleanup.register(
        InProcessChannelBuilder.forName(dataPlaneServerName).directExecutor().build());

    final List<String> appEvents = new java.util.concurrent.CopyOnWriteArrayList<>();
    final AtomicReference<Status> appReceivedStatus = new AtomicReference<>();
    final CountDownLatch headersDeliveredLatch = new CountDownLatch(1);
    final CountDownLatch appCloseLatch = new CountDownLatch(1);
    ClientCall.Listener<String> appListener = new ClientCall.Listener<String>() {
      @Override
      public void onHeaders(Metadata headers) {
        appEvents.add("HEADERS");
        headersDeliveredLatch.countDown();
      }

      @Override
      public void onMessage(String message) {
        appEvents.add("MSG:" + message);
      }

      @Override
      public void onClose(Status status, Metadata trailers) {
        appEvents.add("CLOSE");
        appReceivedStatus.set(status);
        appCloseLatch.countDown();
      }
    };

    CallOptions callOptions = DEFAULT_CALL_OPTIONS.withExecutor(MoreExecutors.directExecutor());
    ClientCall<String, String> proxyCall =
        interceptCall(interceptor, METHOD_BIDI_STREAMING, callOptions, dataPlaneChannel);
    proxyCall.start(appListener, new Metadata());
    proxyCall.request(10);

    assertThat(dataPlaneCallStartedLatch.await(5, TimeUnit.SECONDS)).isTrue();
    ServerCall<String, String> serverCall = serverCallRef.get();

    // 1. Upstream sends response headers; ext_proc responds with request_drain_responses = true.
    // This delivers response headers to the app (clearing savedHeaders) and enters responseDraining
    serverCall.sendHeaders(new Metadata());
    assertThat(headersDeliveredLatch.await(5, TimeUnit.SECONDS)).isTrue();
    assertThat(filterSentDrainLatch.await(5, TimeUnit.SECONDS)).isTrue();

    // 2. While responseDraining is active, upstream sends a message and closes the call.
    // Even though responseTrailerMode is SKIP, onClose must be deferred so it does not overtake
    // the buffered message.
    serverCall.sendMessage("Message During Drain");
    serverCall.close(Status.OK, new Metadata());

    assertThat(appEvents).containsExactly("HEADERS");
    assertThat(appReceivedStatus.get()).isNull();

    // 3. Complete the response drain from ext_proc.
    extProcResponseObserverRef.get().onNext(ProcessingResponse.newBuilder()
        .setResponseBody(BodyResponse.newBuilder()
            .setResponse(CommonResponse.newBuilder()
                .setBodyMutation(BodyMutation.newBuilder()
                    .setStreamedResponse(StreamedBodyResponse.newBuilder()
                        .setDrainComplete(true)
                        .build())
                    .build())
                .build())
            .build())
        .build());

    assertThat(appCloseLatch.await(5, TimeUnit.SECONDS)).isTrue();
    assertThat(extProcStreamCompletedLatch.await(5, TimeUnit.SECONDS)).isTrue();
    assertThat(appEvents).containsExactly("HEADERS", "MSG:Message During Drain", "CLOSE").inOrder();
    assertThat(appReceivedStatus.get().isOk()).isTrue();

    proxyCall.cancel("Cleanup", null);
    channelManager.close();
  }

  @Test
  @SuppressWarnings("unchecked")
  public void requestDrainComplete_isReadyReflectsUpstreamBackpressure() throws Exception {
    ExternalProcessor proto = ExternalProcessor.newBuilder()
        .setGrpcService(GrpcService.newBuilder()
            .setGoogleGrpc(GrpcService.GoogleGrpc.newBuilder()
                .setTargetUri("in-process:///" + extProcServerName)
                .addChannelCredentialsPlugin(Any.newBuilder()
                    .setTypeUrl("type.googleapis.com/envoy.extensions.grpc_service."
                        + "channel_credentials.insecure.v3.InsecureCredentials")
                    .build())
                .build())
            .build())
        .setProcessingMode(ProcessingMode.newBuilder()
            .setRequestBodyMode(ProcessingMode.BodySendMode.GRPC)
            .setResponseBodyMode(ProcessingMode.BodySendMode.GRPC)
            .setResponseTrailerMode(ProcessingMode.HeaderSendMode.SEND)
            .build())
        .build();
    ConfigOrError<ExternalProcessorFilterConfig> configOrError =
        provider.parseFilterConfig(Any.pack(proto), filterContext);
    assertThat(configOrError.errorDetail).isNull();
    ExternalProcessorFilterConfig filterConfig = configOrError.config;

    final CountDownLatch headersHandledLatch = new CountDownLatch(1);
    final CountDownLatch filterSentDrainLatch = new CountDownLatch(1);
    final AtomicReference<StreamObserver<ProcessingResponse>> extProcResponseObserverRef =
        new AtomicReference<>();
    ExternalProcessorGrpc.ExternalProcessorImplBase extProcImpl =
        new ExternalProcessorGrpc.ExternalProcessorImplBase() {
          @Override
          public StreamObserver<ProcessingRequest> process(
              StreamObserver<ProcessingResponse> responseObserver) {
            extProcResponseObserverRef.set(responseObserver);
            return new StreamObserver<ProcessingRequest>() {
              @Override
              public void onNext(ProcessingRequest request) {
                if (request.hasRequestHeaders()) {
                  synchronized (responseObserver) {
                    responseObserver.onNext(ProcessingResponse.newBuilder()
                        .setRequestHeaders(HeadersResponse.newBuilder().build())
                        .build());
                  }
                  headersHandledLatch.countDown();
                } else if (request.hasRequestBody()
                    && request.getRequestBody().getDrainComplete()) {
                  filterSentDrainLatch.countDown();
                }
              }

              @Override
              public void onError(Throwable t) {}

              @Override
              public void onCompleted() {
                synchronized (responseObserver) {
                  responseObserver.onCompleted();
                }
              }
            };
          }
        };
    grpcCleanup.register(InProcessServerBuilder.forName(extProcServerName)
        .addService(extProcImpl)
        .directExecutor()
        .build().start());

    final AtomicBoolean sidecarReady = new AtomicBoolean(true);
    final AtomicBoolean dataPlaneReady = new AtomicBoolean(true);

    CachedChannelManager channelManager = new CachedChannelManager(config ->
        grpcCleanup.register(InProcessChannelBuilder.forName(extProcServerName)
            .directExecutor()
            .intercept(new ClientInterceptor() {
              @Override
              public <ReqT, RespT> ClientCall<ReqT, RespT> interceptCall(
                  MethodDescriptor<ReqT, RespT> method, CallOptions callOptions, Channel next) {
                return new SimpleForwardingClientCall<ReqT, RespT>(
                    next.newCall(method, callOptions)) {
                  @Override
                  public boolean isReady() {
                    return sidecarReady.get();
                  }
                };
              }
            })
            .build()));

    ExternalProcessorClientInterceptor interceptor = new ExternalProcessorClientInterceptor(
        filterConfig, channelManager, scheduler, FAKE_CONTEXT);

    dataPlaneServiceRegistry.addService(ServerServiceDefinition.builder("test.TestService")
        .addMethod(METHOD_CLIENT_STREAMING, ServerCalls.asyncClientStreamingCall(
            new ServerCalls.ClientStreamingMethod<String, String>() {
              @Override
              public StreamObserver<String> invoke(StreamObserver<String> responseObserver) {
                return new StreamObserver<String>() {
                  @Override
                  public void onNext(String value) {}

                  @Override
                  public void onError(Throwable t) {}

                  @Override
                  public void onCompleted() {
                    responseObserver.onNext("Done");
                    responseObserver.onCompleted();
                  }
                };
              }
            }))
        .build());

    ManagedChannel dataPlaneChannel = grpcCleanup.register(
        InProcessChannelBuilder.forName(dataPlaneServerName)
            .directExecutor()
            .intercept(new ClientInterceptor() {
              @Override
              public <ReqT, RespT> ClientCall<ReqT, RespT> interceptCall(
                  MethodDescriptor<ReqT, RespT> method, CallOptions callOptions, Channel next) {
                return new SimpleForwardingClientCall<ReqT, RespT>(
                    next.newCall(method, callOptions)) {
                  @Override
                  public boolean isReady() {
                    return dataPlaneReady.get() && super.isReady();
                  }
                };
              }
            })
            .build());

    CallOptions callOptions = DEFAULT_CALL_OPTIONS.withExecutor(MoreExecutors.directExecutor());
    ClientCall<String, String> proxyCall =
        interceptCall(interceptor, METHOD_CLIENT_STREAMING, callOptions, dataPlaneChannel);
    proxyCall.start(new ClientCall.Listener<String>() {}, new Metadata());

    assertThat(headersHandledLatch.await(5, TimeUnit.SECONDS)).isTrue();

    // Before request draining: normal mode readiness tracks the sidecar, not upstream.
    sidecarReady.set(true);
    dataPlaneReady.set(false);
    assertThat(proxyCall.isReady()).isTrue();
    sidecarReady.set(false);
    dataPlaneReady.set(true);
    assertThat(proxyCall.isReady()).isFalse();
    sidecarReady.set(true);
    assertThat(proxyCall.isReady()).isTrue();

    // Initiate request draining -> isReady() becomes false even when sidecar and upstream are
    // ready.
    extProcResponseObserverRef.get().onNext(ProcessingResponse.newBuilder()
        .setRequestDrainRequests(true)
        .build());
    assertThat(filterSentDrainLatch.await(5, TimeUnit.SECONDS)).isTrue();
    assertThat(proxyCall.isReady()).isFalse();

    // Complete request draining while ext_proc stream remains active for responses.
    extProcResponseObserverRef.get().onNext(ProcessingResponse.newBuilder()
        .setRequestBody(BodyResponse.newBuilder()
            .setResponse(CommonResponse.newBuilder()
                .setBodyMutation(BodyMutation.newBuilder()
                    .setStreamedResponse(StreamedBodyResponse.newBuilder()
                        .setDrainComplete(true)
                        .build())
                    .build())
                .build())
            .build())
        .build());

    // After request drain completes, readiness must reflect upstream backpressure, not sidecar.
    dataPlaneReady.set(false);
    sidecarReady.set(true);
    assertThat(proxyCall.isReady()).isFalse();

    dataPlaneReady.set(true);
    sidecarReady.set(false);
    assertThat(proxyCall.isReady()).isTrue();

    proxyCall.cancel("Cleanup", null);
    channelManager.close();
  }

  @Test
  @SuppressWarnings("unchecked")
  public void duplicateDrainRequestsAfterDrainComplete_areIgnored() throws Exception {
    ExternalProcessor proto = ExternalProcessor.newBuilder()
        .setGrpcService(GrpcService.newBuilder()
            .setGoogleGrpc(GrpcService.GoogleGrpc.newBuilder()
                .setTargetUri("in-process:///" + extProcServerName)
                .addChannelCredentialsPlugin(Any.newBuilder()
                    .setTypeUrl("type.googleapis.com/envoy.extensions.grpc_service."
                        + "channel_credentials.insecure.v3.InsecureCredentials")
                    .build())
                .build())
            .build())
        .setProcessingMode(ProcessingMode.newBuilder()
            .setRequestBodyMode(ProcessingMode.BodySendMode.GRPC)
            .setResponseBodyMode(ProcessingMode.BodySendMode.GRPC)
            .setResponseHeaderMode(ProcessingMode.HeaderSendMode.SEND)
            .setResponseTrailerMode(ProcessingMode.HeaderSendMode.SEND)
            .build())
        .build();
    ConfigOrError<ExternalProcessorFilterConfig> configOrError =
        provider.parseFilterConfig(Any.pack(proto), filterContext);
    assertThat(configOrError.errorDetail).isNull();
    ExternalProcessorFilterConfig filterConfig = configOrError.config;

    final CountDownLatch headersHandledLatch = new CountDownLatch(1);
    final CountDownLatch reqDrainSentLatch = new CountDownLatch(1);
    final CountDownLatch respDrainSentLatch = new CountDownLatch(1);
    final CountDownLatch extProcStreamCompletedLatch = new CountDownLatch(1);
    final AtomicInteger requestDrainCompleteCount = new AtomicInteger(0);
    final AtomicInteger responseDrainCompleteCount = new AtomicInteger(0);
    final AtomicReference<StreamObserver<ProcessingResponse>> extProcResponseObserverRef =
        new AtomicReference<>();

    ExternalProcessorGrpc.ExternalProcessorImplBase extProcImpl =
        new ExternalProcessorGrpc.ExternalProcessorImplBase() {
          @Override
          public StreamObserver<ProcessingRequest> process(
              StreamObserver<ProcessingResponse> responseObserver) {
            extProcResponseObserverRef.set(responseObserver);
            return new StreamObserver<ProcessingRequest>() {
              @Override
              public void onNext(ProcessingRequest request) {
                if (request.hasRequestHeaders()) {
                  synchronized (responseObserver) {
                    responseObserver.onNext(ProcessingResponse.newBuilder()
                        .setRequestHeaders(HeadersResponse.newBuilder().build())
                        .build());
                  }
                  headersHandledLatch.countDown();
                } else if (request.hasRequestBody()
                    && request.getRequestBody().getDrainComplete()) {
                  requestDrainCompleteCount.incrementAndGet();
                  reqDrainSentLatch.countDown();
                } else if (request.hasResponseBody()
                    && request.getResponseBody().getDrainComplete()) {
                  responseDrainCompleteCount.incrementAndGet();
                  respDrainSentLatch.countDown();
                }
              }

              @Override
              public void onError(Throwable t) {}

              @Override
              public void onCompleted() {
                synchronized (responseObserver) {
                  responseObserver.onCompleted();
                }
                extProcStreamCompletedLatch.countDown();
              }
            };
          }
        };
    grpcCleanup.register(InProcessServerBuilder.forName(extProcServerName)
        .addService(extProcImpl)
        .directExecutor()
        .build().start());

    CachedChannelManager channelManager = new CachedChannelManager(config ->
        grpcCleanup.register(
            InProcessChannelBuilder.forName(extProcServerName).directExecutor().build()));

    ExternalProcessorClientInterceptor interceptor = new ExternalProcessorClientInterceptor(
        filterConfig, channelManager, scheduler, FAKE_CONTEXT);

    final List<String> serverReceivedMessages =
        new java.util.concurrent.CopyOnWriteArrayList<>();
    dataPlaneServiceRegistry.addService(ServerServiceDefinition.builder("test.TestService")
        .addMethod(METHOD_BIDI_STREAMING, ServerCalls.asyncBidiStreamingCall(
            new ServerCalls.BidiStreamingMethod<String, String>() {
              @Override
              public StreamObserver<String> invoke(StreamObserver<String> responseObserver) {
                return new StreamObserver<String>() {
                  @Override
                  public void onNext(String value) {
                    serverReceivedMessages.add(value);
                    responseObserver.onNext("Echo: " + value);
                  }

                  @Override
                  public void onError(Throwable t) {}

                  @Override
                  public void onCompleted() {
                    responseObserver.onCompleted();
                  }
                };
              }
            }))
        .build());

    ManagedChannel dataPlaneChannel = grpcCleanup.register(
        InProcessChannelBuilder.forName(dataPlaneServerName).directExecutor().build());

    final List<String> appReceivedMessages = new java.util.concurrent.CopyOnWriteArrayList<>();
    final AtomicReference<Status> appReceivedStatus = new AtomicReference<>();
    final CountDownLatch appCloseLatch = new CountDownLatch(1);
    ClientCall.Listener<String> appListener = new ClientCall.Listener<String>() {
      @Override
      public void onMessage(String message) {
        appReceivedMessages.add(message);
      }

      @Override
      public void onClose(Status status, Metadata trailers) {
        appReceivedStatus.set(status);
        appCloseLatch.countDown();
      }
    };

    CallOptions callOptions = DEFAULT_CALL_OPTIONS.withExecutor(MoreExecutors.directExecutor());
    ClientCall<String, String> proxyCall =
        interceptCall(interceptor, METHOD_BIDI_STREAMING, callOptions, dataPlaneChannel);
    proxyCall.start(appListener, new Metadata());
    proxyCall.request(10);

    assertThat(headersHandledLatch.await(5, TimeUnit.SECONDS)).isTrue();

    // 1. Initiate and complete draining in both directions.
    StreamObserver<ProcessingResponse> extProcResp = extProcResponseObserverRef.get();
    synchronized (extProcResp) {
      extProcResp.onNext(ProcessingResponse.newBuilder()
          .setRequestDrainRequests(true)
          .setRequestDrainResponses(true)
          .build());
    }
    assertThat(reqDrainSentLatch.await(5, TimeUnit.SECONDS)).isTrue();
    assertThat(respDrainSentLatch.await(5, TimeUnit.SECONDS)).isTrue();
    assertThat(requestDrainCompleteCount.get()).isEqualTo(1);
    assertThat(responseDrainCompleteCount.get()).isEqualTo(1);

    synchronized (extProcResp) {
      extProcResp.onNext(ProcessingResponse.newBuilder()
          .setRequestBody(BodyResponse.newBuilder()
              .setResponse(CommonResponse.newBuilder()
                  .setBodyMutation(BodyMutation.newBuilder()
                      .setStreamedResponse(StreamedBodyResponse.newBuilder()
                          .setDrainComplete(true)
                          .build())
                      .build())
                  .build())
              .build())
          .build());
      extProcResp.onNext(ProcessingResponse.newBuilder()
          .setResponseBody(BodyResponse.newBuilder()
              .setResponse(CommonResponse.newBuilder()
                  .setBodyMutation(BodyMutation.newBuilder()
                      .setStreamedResponse(StreamedBodyResponse.newBuilder()
                          .setDrainComplete(true)
                          .build())
                      .build())
                  .build())
              .build())
          .build());
    }
    assertThat(proxyCall.isReady()).isTrue();

    // 2. Ext-proc erroneously sends a 2nd drain request in both directions (without ever acking
    //    a 2nd drain_complete). Both must be ignored.
    synchronized (extProcResp) {
      extProcResp.onNext(ProcessingResponse.newBuilder()
          .setRequestDrainRequests(true)
          .setRequestDrainResponses(true)
          .build());
    }

    assertThat(requestDrainCompleteCount.get()).isEqualTo(1);
    assertThat(responseDrainCompleteCount.get()).isEqualTo(1);
    assertThat(proxyCall.isReady()).isTrue();

    // 3. Subsequent request/response traffic and close complete normally without hanging.
    proxyCall.sendMessage("After Duplicate Drain");
    proxyCall.halfClose();

    assertThat(appCloseLatch.await(5, TimeUnit.SECONDS)).isTrue();
    assertThat(extProcStreamCompletedLatch.await(5, TimeUnit.SECONDS)).isTrue();
    assertThat(serverReceivedMessages).containsExactly("After Duplicate Drain");
    assertThat(appReceivedMessages).containsExactly("Echo: After Duplicate Drain");
    assertThat(appReceivedStatus.get().isOk()).isTrue();

    proxyCall.cancel("Cleanup", null);
    channelManager.close();
  }

  @Test
  @SuppressWarnings("unchecked")
  public void
      drainingStartsBeforeRequestHeadersResponse_mutationsInSubsequentRequestHeadersAreApplied()
      throws Exception {
    ExternalProcessor proto = ExternalProcessor.newBuilder()
        .setGrpcService(GrpcService.newBuilder()
            .setGoogleGrpc(GrpcService.GoogleGrpc.newBuilder()
                .setTargetUri("in-process:///" + extProcServerName)
                .addChannelCredentialsPlugin(Any.newBuilder()
                    .setTypeUrl("type.googleapis.com/envoy.extensions.grpc_service."
                        + "channel_credentials.insecure.v3.InsecureCredentials")
                    .build())
                .build())
            .build())
        .setProcessingMode(ProcessingMode.newBuilder()
            .setRequestBodyMode(ProcessingMode.BodySendMode.GRPC)
            .setResponseBodyMode(ProcessingMode.BodySendMode.GRPC)
            .setResponseHeaderMode(ProcessingMode.HeaderSendMode.SEND)
            .setResponseTrailerMode(ProcessingMode.HeaderSendMode.SEND)
            .build())
        .build();
    ConfigOrError<ExternalProcessorFilterConfig> configOrError =
        provider.parseFilterConfig(Any.pack(proto), filterContext);
    assertThat(configOrError.errorDetail).isNull();
    ExternalProcessorFilterConfig filterConfig = configOrError.config;

    final CountDownLatch reqHeadersReceivedLatch = new CountDownLatch(1);
    final CountDownLatch reqDrainSentLatch = new CountDownLatch(1);
    final CountDownLatch respDrainSentLatch = new CountDownLatch(1);
    final CountDownLatch extProcStreamCompletedLatch = new CountDownLatch(1);
    final AtomicReference<StreamObserver<ProcessingResponse>> extProcResponseObserverRef =
        new AtomicReference<>();

    ExternalProcessorGrpc.ExternalProcessorImplBase extProcImpl =
        new ExternalProcessorGrpc.ExternalProcessorImplBase() {
          @Override
          public StreamObserver<ProcessingRequest> process(
              StreamObserver<ProcessingResponse> responseObserver) {
            extProcResponseObserverRef.set(responseObserver);
            return new StreamObserver<ProcessingRequest>() {
              @Override
              public void onNext(ProcessingRequest request) {
                if (request.hasRequestHeaders()) {
                  reqHeadersReceivedLatch.countDown();
                } else if (request.hasRequestBody()
                    && request.getRequestBody().getDrainComplete()) {
                  reqDrainSentLatch.countDown();
                } else if (request.hasResponseBody()
                    && request.getResponseBody().getDrainComplete()) {
                  respDrainSentLatch.countDown();
                }
              }

              @Override
              public void onError(Throwable t) {}

              @Override
              public void onCompleted() {
                synchronized (responseObserver) {
                  responseObserver.onCompleted();
                }
                extProcStreamCompletedLatch.countDown();
              }
            };
          }
        };
    grpcCleanup.register(InProcessServerBuilder.forName(extProcServerName)
        .addService(extProcImpl)
        .directExecutor()
        .build().start());

    CachedChannelManager channelManager = new CachedChannelManager(config ->
        grpcCleanup.register(
            InProcessChannelBuilder.forName(extProcServerName).directExecutor().build()));

    ExternalProcessorClientInterceptor interceptor = new ExternalProcessorClientInterceptor(
        filterConfig, channelManager, scheduler, FAKE_CONTEXT);

    final AtomicBoolean dataPlaneStarted = new AtomicBoolean(false);
    final AtomicReference<Metadata> capturedHeaders = new AtomicReference<>();
    final CountDownLatch dataPlaneStartedLatch = new CountDownLatch(1);
    dataPlaneServiceRegistry.addService(ServerInterceptors.intercept(
        ServerServiceDefinition.builder("test.TestService")
            .addMethod(METHOD_BIDI_STREAMING, ServerCalls.asyncBidiStreamingCall(
                new ServerCalls.BidiStreamingMethod<String, String>() {
                  @Override
                  public StreamObserver<String> invoke(StreamObserver<String> responseObserver) {
                    return new StreamObserver<String>() {
                      @Override
                      public void onNext(String value) {
                        responseObserver.onNext("Echo: " + value);
                      }

                      @Override
                      public void onError(Throwable t) {}

                      @Override
                      public void onCompleted() {
                        responseObserver.onCompleted();
                      }
                    };
                  }
                }))
            .build(),
        new ServerInterceptor() {
          @Override
          public <ReqT, RespT> ServerCall.Listener<ReqT> interceptCall(
              ServerCall<ReqT, RespT> call,
              Metadata headers,
              ServerCallHandler<ReqT, RespT> next) {
            dataPlaneStarted.set(true);
            capturedHeaders.set(headers);
            dataPlaneStartedLatch.countDown();
            return next.startCall(call, headers);
          }
        }));

    ManagedChannel dataPlaneChannel = grpcCleanup.register(
        InProcessChannelBuilder.forName(dataPlaneServerName).directExecutor().build());

    final List<String> appReceivedMessages = new java.util.concurrent.CopyOnWriteArrayList<>();
    final AtomicReference<Status> appReceivedStatus = new AtomicReference<>();
    final CountDownLatch appCloseLatch = new CountDownLatch(1);
    ClientCall.Listener<String> appListener = new ClientCall.Listener<String>() {
      @Override
      public void onMessage(String message) {
        appReceivedMessages.add(message);
      }

      @Override
      public void onClose(Status status, Metadata trailers) {
        appReceivedStatus.set(status);
        appCloseLatch.countDown();
      }
    };

    CallOptions callOptions = DEFAULT_CALL_OPTIONS.withExecutor(MoreExecutors.directExecutor());
    ClientCall<String, String> proxyCall =
        interceptCall(interceptor, METHOD_BIDI_STREAMING, callOptions, dataPlaneChannel);
    proxyCall.start(appListener, new Metadata());
    proxyCall.request(10);

    assertThat(reqHeadersReceivedLatch.await(5, TimeUnit.SECONDS)).isTrue();

    // 1. Ext-proc initiates draining BEFORE sending request_headers response.
    StreamObserver<ProcessingResponse> extProcResp = extProcResponseObserverRef.get();
    synchronized (extProcResp) {
      extProcResp.onNext(ProcessingResponse.newBuilder()
          .setRequestDrainRequests(true)
          .setRequestDrainResponses(true)
          .build());
    }
    assertThat(reqDrainSentLatch.await(5, TimeUnit.SECONDS)).isTrue();
    assertThat(respDrainSentLatch.await(5, TimeUnit.SECONDS)).isTrue();

    // Call must NOT have been eagerly activated yet so subsequent header mutations are not lost.
    assertThat(dataPlaneStarted.get()).isFalse();
    assertThat(proxyCall.isReady()).isFalse();

    // 2. Ext-proc now sends request_headers response with a header mutation.
    synchronized (extProcResp) {
      extProcResp.onNext(ProcessingResponse.newBuilder()
          .setRequestHeaders(HeadersResponse.newBuilder()
              .setResponse(CommonResponse.newBuilder()
                  .setHeaderMutation(HeaderMutation.newBuilder()
                      .addSetHeaders(
                          io.envoyproxy.envoy.config.core.v3.HeaderValueOption.newBuilder()
                              .setHeader(
                                  io.envoyproxy.envoy.config.core.v3.HeaderValue.newBuilder()
                                      .setKey("x-mutated-after-drain")
                                      .setValue("true")
                                      .build())
                              .build())
                      .build())
                  .build())
              .build())
          .build());
    }

    assertThat(dataPlaneStartedLatch.await(5, TimeUnit.SECONDS)).isTrue();
    Metadata.Key<String> mutatedKey =
        Metadata.Key.of("x-mutated-after-drain", Metadata.ASCII_STRING_MARSHALLER);
    assertThat(capturedHeaders.get().get(mutatedKey)).isEqualTo("true");

    // 3. Complete both drains and finish the RPC.
    synchronized (extProcResp) {
      extProcResp.onNext(ProcessingResponse.newBuilder()
          .setRequestBody(BodyResponse.newBuilder()
              .setResponse(CommonResponse.newBuilder()
                  .setBodyMutation(BodyMutation.newBuilder()
                      .setStreamedResponse(StreamedBodyResponse.newBuilder()
                          .setDrainComplete(true)
                          .build())
                      .build())
                  .build())
              .build())
          .build());
      extProcResp.onNext(ProcessingResponse.newBuilder()
          .setResponseBody(BodyResponse.newBuilder()
              .setResponse(CommonResponse.newBuilder()
                  .setBodyMutation(BodyMutation.newBuilder()
                      .setStreamedResponse(StreamedBodyResponse.newBuilder()
                          .setDrainComplete(true)
                          .build())
                      .build())
                  .build())
              .build())
          .build());
    }

    proxyCall.sendMessage("Hello");
    proxyCall.halfClose();

    assertThat(appCloseLatch.await(5, TimeUnit.SECONDS)).isTrue();
    assertThat(extProcStreamCompletedLatch.await(5, TimeUnit.SECONDS)).isTrue();
    assertThat(appReceivedMessages).containsExactly("Echo: Hello");
    assertThat(appReceivedStatus.get().isOk()).isTrue();

    proxyCall.cancel("Cleanup", null);
    channelManager.close();
  }

  @Test
  @SuppressWarnings("unchecked")
  public void extProcOkCloseWithOutstandingRequestMessageAfterHalfClose_failsCallWithInternal()
      throws Exception {
    ExternalProcessor proto = ExternalProcessor.newBuilder()
        .setGrpcService(GrpcService.newBuilder()
            .setGoogleGrpc(GrpcService.GoogleGrpc.newBuilder()
                .setTargetUri("in-process:///" + extProcServerName)
                .addChannelCredentialsPlugin(Any.newBuilder()
                    .setTypeUrl("type.googleapis.com/envoy.extensions.grpc_service."
                        + "channel_credentials.insecure.v3.InsecureCredentials")
                    .build())
                .build())
            .build())
        .setFailureModeAllow(true)
        .setProcessingMode(ProcessingMode.newBuilder()
            .setRequestBodyMode(ProcessingMode.BodySendMode.GRPC)
            .setResponseBodyMode(ProcessingMode.BodySendMode.NONE)
            .build())
        .build();
    ConfigOrError<ExternalProcessorFilterConfig> configOrError =
        provider.parseFilterConfig(Any.pack(proto), filterContext);
    assertThat(configOrError.errorDetail).isNull();
    ExternalProcessorFilterConfig filterConfig = configOrError.config;

    final CountDownLatch headersHandledLatch = new CountDownLatch(1);
    final CountDownLatch extProcReceivedBodyLatch = new CountDownLatch(1);
    final CountDownLatch extProcReceivedEosLatch = new CountDownLatch(1);
    final AtomicReference<StreamObserver<ProcessingResponse>> extProcResponseObserverRef =
        new AtomicReference<>();

    ExternalProcessorGrpc.ExternalProcessorImplBase extProcImpl =
        new ExternalProcessorGrpc.ExternalProcessorImplBase() {
          @Override
          public StreamObserver<ProcessingRequest> process(
              StreamObserver<ProcessingResponse> responseObserver) {
            extProcResponseObserverRef.set(responseObserver);
            return new StreamObserver<ProcessingRequest>() {
              @Override
              public void onNext(ProcessingRequest request) {
                if (request.hasRequestHeaders()) {
                  synchronized (responseObserver) {
                    responseObserver.onNext(ProcessingResponse.newBuilder()
                        .setRequestHeaders(HeadersResponse.newBuilder().build())
                        .build());
                  }
                  headersHandledLatch.countDown();
                } else if (request.hasRequestBody()) {
                  if (request.getRequestBody().getEndOfStreamWithoutMessage()) {
                    extProcReceivedEosLatch.countDown();
                  } else {
                    extProcReceivedBodyLatch.countDown();
                  }
                }
              }

              @Override
              public void onError(Throwable t) {}

              @Override
              public void onCompleted() {}
            };
          }
        };
    grpcCleanup.register(InProcessServerBuilder.forName(extProcServerName)
        .addService(extProcImpl)
        .directExecutor()
        .build().start());

    CachedChannelManager channelManager = new CachedChannelManager(config ->
        grpcCleanup.register(
            InProcessChannelBuilder.forName(extProcServerName).directExecutor().build()));

    ExternalProcessorClientInterceptor interceptor = new ExternalProcessorClientInterceptor(
        filterConfig, channelManager, scheduler, FAKE_CONTEXT);

    final List<String> serverReceivedMessages =
        new java.util.concurrent.CopyOnWriteArrayList<>();
    dataPlaneServiceRegistry.addService(ServerServiceDefinition.builder("test.TestService")
        .addMethod(METHOD_CLIENT_STREAMING, ServerCalls.asyncClientStreamingCall(
            new ServerCalls.ClientStreamingMethod<String, String>() {
              @Override
              public StreamObserver<String> invoke(StreamObserver<String> responseObserver) {
                return new StreamObserver<String>() {
                  @Override
                  public void onNext(String value) {
                    serverReceivedMessages.add(value);
                  }

                  @Override
                  public void onError(Throwable t) {}

                  @Override
                  public void onCompleted() {
                    responseObserver.onNext("Done");
                    responseObserver.onCompleted();
                  }
                };
              }
            }))
        .build());

    ManagedChannel dataPlaneChannel = grpcCleanup.register(
        InProcessChannelBuilder.forName(dataPlaneServerName).directExecutor().build());

    final AtomicReference<Status> appReceivedStatus = new AtomicReference<>();
    final CountDownLatch appCloseLatch = new CountDownLatch(1);
    ClientCall.Listener<String> appListener = new ClientCall.Listener<String>() {
      @Override
      public void onClose(Status status, Metadata trailers) {
        appReceivedStatus.set(status);
        appCloseLatch.countDown();
      }
    };

    CallOptions callOptions = DEFAULT_CALL_OPTIONS.withExecutor(MoreExecutors.directExecutor());
    ClientCall<String, String> proxyCall =
        interceptCall(interceptor, METHOD_CLIENT_STREAMING, callOptions, dataPlaneChannel);
    proxyCall.start(appListener, new Metadata());
    proxyCall.request(1);

    assertThat(headersHandledLatch.await(5, TimeUnit.SECONDS)).isTrue();

    // Send a request body message and immediately half-close.
    proxyCall.sendMessage("In-Flight Request");
    proxyCall.halfClose();
    assertThat(extProcReceivedBodyLatch.await(5, TimeUnit.SECONDS)).isTrue();
    assertThat(extProcReceivedEosLatch.await(5, TimeUnit.SECONDS)).isTrue();

    // Ext-proc closes with OK without echoing the in-flight request message back.
    synchronized (extProcResponseObserverRef.get()) {
      extProcResponseObserverRef.get().onCompleted();
    }

    assertThat(appCloseLatch.await(5, TimeUnit.SECONDS)).isTrue();
    assertThat(appReceivedStatus.get().getCode()).isEqualTo(Status.Code.INTERNAL);
    assertThat(serverReceivedMessages).isEmpty();

    proxyCall.cancel("Cleanup", null);
    channelManager.close();
  }

  @Test
  @SuppressWarnings("unchecked")
  public void extProcOkCloseWithOutstandingResponseMessageAfterTrailers_failsCallWithInternal()
      throws Exception {
    ExternalProcessor proto = ExternalProcessor.newBuilder()
        .setGrpcService(GrpcService.newBuilder()
            .setGoogleGrpc(GrpcService.GoogleGrpc.newBuilder()
                .setTargetUri("in-process:///" + extProcServerName)
                .addChannelCredentialsPlugin(Any.newBuilder()
                    .setTypeUrl("type.googleapis.com/envoy.extensions.grpc_service."
                        + "channel_credentials.insecure.v3.InsecureCredentials")
                    .build())
                .build())
            .build())
        .setFailureModeAllow(true)
        .setProcessingMode(ProcessingMode.newBuilder()
            .setRequestBodyMode(ProcessingMode.BodySendMode.NONE)
            .setResponseHeaderMode(ProcessingMode.HeaderSendMode.SEND)
            .setResponseBodyMode(ProcessingMode.BodySendMode.GRPC)
            .setResponseTrailerMode(ProcessingMode.HeaderSendMode.SEND)
            .build())
        .build();
    ConfigOrError<ExternalProcessorFilterConfig> configOrError =
        provider.parseFilterConfig(Any.pack(proto), filterContext);
    assertThat(configOrError.errorDetail).isNull();
    ExternalProcessorFilterConfig filterConfig = configOrError.config;

    final CountDownLatch extProcReceivedRespBodyLatch = new CountDownLatch(1);
    final CountDownLatch extProcReceivedRespTrailersLatch = new CountDownLatch(1);
    final AtomicReference<StreamObserver<ProcessingResponse>> extProcResponseObserverRef =
        new AtomicReference<>();

    ExternalProcessorGrpc.ExternalProcessorImplBase extProcImpl =
        new ExternalProcessorGrpc.ExternalProcessorImplBase() {
          @Override
          public StreamObserver<ProcessingRequest> process(
              StreamObserver<ProcessingResponse> responseObserver) {
            extProcResponseObserverRef.set(responseObserver);
            return new StreamObserver<ProcessingRequest>() {
              @Override
              public void onNext(ProcessingRequest request) {
                if (request.hasRequestHeaders()) {
                  synchronized (responseObserver) {
                    responseObserver.onNext(ProcessingResponse.newBuilder()
                        .setRequestHeaders(HeadersResponse.newBuilder().build())
                        .build());
                  }
                } else if (request.hasResponseHeaders()) {
                  synchronized (responseObserver) {
                    responseObserver.onNext(ProcessingResponse.newBuilder()
                        .setResponseHeaders(HeadersResponse.newBuilder().build())
                        .build());
                  }
                } else if (request.hasResponseBody()) {
                  extProcReceivedRespBodyLatch.countDown();
                } else if (request.hasResponseTrailers()) {
                  extProcReceivedRespTrailersLatch.countDown();
                }
              }

              @Override
              public void onError(Throwable t) {}

              @Override
              public void onCompleted() {}
            };
          }
        };
    grpcCleanup.register(InProcessServerBuilder.forName(extProcServerName)
        .addService(extProcImpl)
        .directExecutor()
        .build().start());

    CachedChannelManager channelManager = new CachedChannelManager(config ->
        grpcCleanup.register(
            InProcessChannelBuilder.forName(extProcServerName).directExecutor().build()));

    ExternalProcessorClientInterceptor interceptor = new ExternalProcessorClientInterceptor(
        filterConfig, channelManager, scheduler, FAKE_CONTEXT);

    dataPlaneServiceRegistry.addService(ServerServiceDefinition.builder("test.TestService")
        .addMethod(METHOD_SAY_HELLO, ServerCalls.asyncUnaryCall(
            (request, responseObserver) -> {
              responseObserver.onNext("In-Flight Response");
              responseObserver.onCompleted();
            }))
        .build());

    ManagedChannel dataPlaneChannel = grpcCleanup.register(
        InProcessChannelBuilder.forName(dataPlaneServerName).directExecutor().build());

    final List<String> appReceivedMessages = new java.util.concurrent.CopyOnWriteArrayList<>();
    final AtomicReference<Status> appReceivedStatus = new AtomicReference<>();
    final CountDownLatch appCloseLatch = new CountDownLatch(1);
    ClientCall.Listener<String> appListener = new ClientCall.Listener<String>() {
      @Override
      public void onMessage(String message) {
        appReceivedMessages.add(message);
      }

      @Override
      public void onClose(Status status, Metadata trailers) {
        appReceivedStatus.set(status);
        appCloseLatch.countDown();
      }
    };

    CallOptions callOptions = DEFAULT_CALL_OPTIONS.withExecutor(MoreExecutors.directExecutor());
    ClientCall<String, String> proxyCall =
        interceptCall(interceptor, METHOD_SAY_HELLO, callOptions, dataPlaneChannel);
    proxyCall.start(appListener, new Metadata());
    proxyCall.request(2);
    proxyCall.sendMessage("Hello");
    proxyCall.halfClose();

    assertThat(extProcReceivedRespBodyLatch.await(5, TimeUnit.SECONDS)).isTrue();
    assertThat(extProcReceivedRespTrailersLatch.await(5, TimeUnit.SECONDS)).isTrue();

    // Ext-proc closes with OK without echoing the in-flight response message back.
    synchronized (extProcResponseObserverRef.get()) {
      extProcResponseObserverRef.get().onCompleted();
    }

    assertThat(appCloseLatch.await(5, TimeUnit.SECONDS)).isTrue();
    assertThat(appReceivedStatus.get().getCode()).isEqualTo(Status.Code.INTERNAL);
    assertThat(appReceivedMessages).isEmpty();

    proxyCall.cancel("Cleanup", null);
    channelManager.close();
  }

  @Test
  @SuppressWarnings("unchecked")
  public void immediateResponseDuringResponseDraining_discardsBufferedHeadersAndMessagesAndCloses()
      throws Exception {
    ExternalProcessor proto = ExternalProcessor.newBuilder()
        .setGrpcService(GrpcService.newBuilder()
            .setGoogleGrpc(GrpcService.GoogleGrpc.newBuilder()
                .setTargetUri("in-process:///" + extProcServerName)
                .addChannelCredentialsPlugin(Any.newBuilder()
                    .setTypeUrl("type.googleapis.com/envoy.extensions.grpc_service."
                        + "channel_credentials.insecure.v3.InsecureCredentials")
                    .build())
                .build())
            .build())
        .setProcessingMode(ProcessingMode.newBuilder()
            .setRequestBodyMode(ProcessingMode.BodySendMode.NONE)
            .setResponseHeaderMode(ProcessingMode.HeaderSendMode.SEND)
            .setResponseBodyMode(ProcessingMode.BodySendMode.GRPC)
            .setResponseTrailerMode(ProcessingMode.HeaderSendMode.SEND)
            .build())
        .build();
    ConfigOrError<ExternalProcessorFilterConfig> configOrError =
        provider.parseFilterConfig(Any.pack(proto), filterContext);
    assertThat(configOrError.errorDetail).isNull();
    ExternalProcessorFilterConfig filterConfig = configOrError.config;

    final CountDownLatch filterSentDrainLatch = new CountDownLatch(1);
    final CountDownLatch extProcStreamCompletedLatch = new CountDownLatch(1);
    final AtomicBoolean extProcReceivedResponseTrailers = new AtomicBoolean(false);
    final AtomicReference<StreamObserver<ProcessingResponse>> extProcResponseObserverRef =
        new AtomicReference<>();

    ExternalProcessorGrpc.ExternalProcessorImplBase extProcImpl =
        new ExternalProcessorGrpc.ExternalProcessorImplBase() {
          @Override
          public StreamObserver<ProcessingRequest> process(
              StreamObserver<ProcessingResponse> responseObserver) {
            extProcResponseObserverRef.set(responseObserver);
            return new StreamObserver<ProcessingRequest>() {
              @Override
              public void onNext(ProcessingRequest request) {
                if (request.hasRequestHeaders()) {
                  synchronized (responseObserver) {
                    responseObserver.onNext(ProcessingResponse.newBuilder()
                        .setRequestHeaders(HeadersResponse.newBuilder().build())
                        .setRequestDrainResponses(true)
                        .build());
                  }
                } else if (request.hasResponseBody()
                    && request.getResponseBody().getDrainComplete()) {
                  filterSentDrainLatch.countDown();
                } else if (request.hasResponseTrailers()) {
                  extProcReceivedResponseTrailers.set(true);
                }
              }

              @Override
              public void onError(Throwable t) {}

              @Override
              public void onCompleted() {
                synchronized (responseObserver) {
                  responseObserver.onCompleted();
                }
                extProcStreamCompletedLatch.countDown();
              }
            };
          }
        };
    grpcCleanup.register(InProcessServerBuilder.forName(extProcServerName)
        .addService(extProcImpl)
        .directExecutor()
        .build().start());

    CachedChannelManager channelManager = new CachedChannelManager(config ->
        grpcCleanup.register(
            InProcessChannelBuilder.forName(extProcServerName).directExecutor().build()));

    ExternalProcessorClientInterceptor interceptor = new ExternalProcessorClientInterceptor(
        filterConfig, channelManager, scheduler, FAKE_CONTEXT);

    final AtomicReference<StreamObserver<String>> dataPlaneResponseObserverRef =
        new AtomicReference<>();
    final CountDownLatch dataPlaneStartedLatch = new CountDownLatch(1);
    dataPlaneServiceRegistry.addService(ServerServiceDefinition.builder("test.TestService")
        .addMethod(METHOD_BIDI_STREAMING, ServerCalls.asyncBidiStreamingCall(
            new ServerCalls.BidiStreamingMethod<String, String>() {
              @Override
              public StreamObserver<String> invoke(StreamObserver<String> responseObserver) {
                dataPlaneResponseObserverRef.set(responseObserver);
                dataPlaneStartedLatch.countDown();
                return new StreamObserver<String>() {
                  @Override
                  public void onNext(String value) {}

                  @Override
                  public void onError(Throwable t) {}

                  @Override
                  public void onCompleted() {}
                };
              }
            }))
        .build());

    ManagedChannel dataPlaneChannel = grpcCleanup.register(
        InProcessChannelBuilder.forName(dataPlaneServerName).directExecutor().build());

    final List<String> appEvents = new java.util.concurrent.CopyOnWriteArrayList<>();
    final AtomicReference<Status> appReceivedStatus = new AtomicReference<>();
    final AtomicReference<Metadata> appReceivedTrailers = new AtomicReference<>();
    final CountDownLatch appCloseLatch = new CountDownLatch(1);
    ClientCall.Listener<String> appListener = new ClientCall.Listener<String>() {
      @Override
      public void onHeaders(Metadata headers) {
        appEvents.add("HEADERS");
      }

      @Override
      public void onMessage(String message) {
        appEvents.add("MSG:" + message);
      }

      @Override
      public void onClose(Status status, Metadata trailers) {
        appEvents.add("CLOSE:" + status.getCode());
        appReceivedStatus.set(status);
        appReceivedTrailers.set(trailers);
        appCloseLatch.countDown();
      }
    };

    CallOptions callOptions = DEFAULT_CALL_OPTIONS.withExecutor(MoreExecutors.directExecutor());
    ClientCall<String, String> proxyCall =
        interceptCall(interceptor, METHOD_BIDI_STREAMING, callOptions, dataPlaneChannel);
    proxyCall.start(appListener, new Metadata());
    proxyCall.request(10);

    assertThat(filterSentDrainLatch.await(5, TimeUnit.SECONDS)).isTrue();
    assertThat(dataPlaneStartedLatch.await(5, TimeUnit.SECONDS)).isTrue();

    // Upstream sends headers, message, and closes while response draining is in progress.
    dataPlaneResponseObserverRef.get().onNext("Buffered Response Msg");
    dataPlaneResponseObserverRef.get().onCompleted();
    assertThat(appEvents).isEmpty();

    // Ext-proc sends ImmediateResponse instead of finishing the drain.
    synchronized (extProcResponseObserverRef.get()) {
      extProcResponseObserverRef.get().onNext(ProcessingResponse.newBuilder()
          .setImmediateResponse(ImmediateResponse.newBuilder()
              .setGrpcStatus(io.envoyproxy.envoy.service.ext_proc.v3.GrpcStatus.newBuilder()
                  .setStatus(Status.PERMISSION_DENIED.getCode().value())
                  .build())
              .setDetails("Denied during drain")
              .setHeaders(HeaderMutation.newBuilder()
                  .addSetHeaders(
                      io.envoyproxy.envoy.config.core.v3.HeaderValueOption.newBuilder()
                          .setHeader(
                              io.envoyproxy.envoy.config.core.v3.HeaderValue.newBuilder()
                                  .setKey("x-immediate")
                                  .setValue("yes")
                                  .build())
                          .build())
                  .build())
              .build())
          .build());
    }

    assertThat(appCloseLatch.await(5, TimeUnit.SECONDS)).isTrue();
    assertThat(extProcStreamCompletedLatch.await(5, TimeUnit.SECONDS)).isTrue();
    assertThat(appEvents).containsExactly("CLOSE:PERMISSION_DENIED");
    assertThat(appReceivedStatus.get().getCode()).isEqualTo(Status.Code.PERMISSION_DENIED);
    assertThat(appReceivedStatus.get().getDescription()).isEqualTo("Denied during drain");
    Metadata.Key<String> immediateKey =
        Metadata.Key.of("x-immediate", Metadata.ASCII_STRING_MARSHALLER);
    assertThat(appReceivedTrailers.get().get(immediateKey)).isEqualTo("yes");
    assertThat(extProcReceivedResponseTrailers.get()).isFalse();

    proxyCall.cancel("Cleanup", null);
    channelManager.close();
  }

  @Test
  @SuppressWarnings("unchecked")
  public void unexpectedRequestDrainComplete_treatedAsStreamFailure() throws Exception {
    ExternalProcessor proto = ExternalProcessor.newBuilder()
        .setGrpcService(GrpcService.newBuilder()
            .setGoogleGrpc(GrpcService.GoogleGrpc.newBuilder()
                .setTargetUri("in-process:///" + extProcServerName)
                .addChannelCredentialsPlugin(Any.newBuilder()
                    .setTypeUrl("type.googleapis.com/envoy.extensions.grpc_service."
                        + "channel_credentials.insecure.v3.InsecureCredentials")
                    .build())
                .build())
            .build())
        .setFailureModeAllow(false)
        .setProcessingMode(ProcessingMode.newBuilder()
            .setRequestBodyMode(ProcessingMode.BodySendMode.GRPC)
            .setResponseBodyMode(ProcessingMode.BodySendMode.NONE)
            .build())
        .build();
    ConfigOrError<ExternalProcessorFilterConfig> configOrError =
        provider.parseFilterConfig(Any.pack(proto), filterContext);
    assertThat(configOrError.errorDetail).isNull();
    ExternalProcessorFilterConfig filterConfig = configOrError.config;

    final CountDownLatch headersHandledLatch = new CountDownLatch(1);
    final CountDownLatch extProcErrorLatch = new CountDownLatch(1);
    final AtomicReference<StreamObserver<ProcessingResponse>> extProcResponseObserverRef =
        new AtomicReference<>();

    ExternalProcessorGrpc.ExternalProcessorImplBase extProcImpl =
        new ExternalProcessorGrpc.ExternalProcessorImplBase() {
          @Override
          public StreamObserver<ProcessingRequest> process(
              StreamObserver<ProcessingResponse> responseObserver) {
            extProcResponseObserverRef.set(responseObserver);
            return new StreamObserver<ProcessingRequest>() {
              @Override
              public void onNext(ProcessingRequest request) {
                if (request.hasRequestHeaders()) {
                  synchronized (responseObserver) {
                    responseObserver.onNext(ProcessingResponse.newBuilder()
                        .setRequestHeaders(HeadersResponse.newBuilder().build())
                        .build());
                  }
                  headersHandledLatch.countDown();
                }
              }

              @Override
              public void onError(Throwable t) {
                extProcErrorLatch.countDown();
              }

              @Override
              public void onCompleted() {}
            };
          }
        };
    grpcCleanup.register(InProcessServerBuilder.forName(extProcServerName)
        .addService(extProcImpl)
        .directExecutor()
        .build().start());

    CachedChannelManager channelManager = new CachedChannelManager(config ->
        grpcCleanup.register(
            InProcessChannelBuilder.forName(extProcServerName).directExecutor().build()));

    ExternalProcessorClientInterceptor interceptor = new ExternalProcessorClientInterceptor(
        filterConfig, channelManager, scheduler, FAKE_CONTEXT);

    dataPlaneServiceRegistry.addService(ServerServiceDefinition.builder("test.TestService")
        .addMethod(METHOD_CLIENT_STREAMING, ServerCalls.asyncClientStreamingCall(
            new ServerCalls.ClientStreamingMethod<String, String>() {
              @Override
              public StreamObserver<String> invoke(StreamObserver<String> responseObserver) {
                return new StreamObserver<String>() {
                  @Override
                  public void onNext(String value) {}

                  @Override
                  public void onError(Throwable t) {}

                  @Override
                  public void onCompleted() {
                    responseObserver.onNext("Done");
                    responseObserver.onCompleted();
                  }
                };
              }
            }))
        .build());

    ManagedChannel dataPlaneChannel = grpcCleanup.register(
        InProcessChannelBuilder.forName(dataPlaneServerName).directExecutor().build());

    final AtomicReference<Status> appReceivedStatus = new AtomicReference<>();
    final CountDownLatch appCloseLatch = new CountDownLatch(1);
    ClientCall.Listener<String> appListener = new ClientCall.Listener<String>() {
      @Override
      public void onClose(Status status, Metadata trailers) {
        appReceivedStatus.set(status);
        appCloseLatch.countDown();
      }
    };

    CallOptions callOptions = DEFAULT_CALL_OPTIONS.withExecutor(MoreExecutors.directExecutor());
    ClientCall<String, String> proxyCall =
        interceptCall(interceptor, METHOD_CLIENT_STREAMING, callOptions, dataPlaneChannel);
    proxyCall.start(appListener, new Metadata());
    proxyCall.request(1);

    assertThat(headersHandledLatch.await(5, TimeUnit.SECONDS)).isTrue();

    // Ext-proc sends request drain_complete without ever requesting a drain.
    synchronized (extProcResponseObserverRef.get()) {
      extProcResponseObserverRef.get().onNext(ProcessingResponse.newBuilder()
          .setRequestBody(BodyResponse.newBuilder()
              .setResponse(CommonResponse.newBuilder()
                  .setBodyMutation(BodyMutation.newBuilder()
                      .setStreamedResponse(StreamedBodyResponse.newBuilder()
                          .setDrainComplete(true)
                          .build())
                      .build())
                  .build())
              .build())
          .build());
    }

    assertThat(appCloseLatch.await(5, TimeUnit.SECONDS)).isTrue();
    assertThat(extProcErrorLatch.await(5, TimeUnit.SECONDS)).isTrue();
    assertThat(appReceivedStatus.get().getCode()).isEqualTo(Status.Code.INTERNAL);
    assertThat(appReceivedStatus.get().getCause()).isNotNull();
    assertThat(appReceivedStatus.get().getCause().getMessage())
        .contains("Received unexpected request drain_complete");

    proxyCall.cancel("Cleanup", null);
    channelManager.close();
  }

  @Test
  @SuppressWarnings("unchecked")
  public void unexpectedResponseDrainComplete_treatedAsStreamFailure() throws Exception {
    ExternalProcessor proto = ExternalProcessor.newBuilder()
        .setGrpcService(GrpcService.newBuilder()
            .setGoogleGrpc(GrpcService.GoogleGrpc.newBuilder()
                .setTargetUri("in-process:///" + extProcServerName)
                .addChannelCredentialsPlugin(Any.newBuilder()
                    .setTypeUrl("type.googleapis.com/envoy.extensions.grpc_service."
                        + "channel_credentials.insecure.v3.InsecureCredentials")
                    .build())
                .build())
            .build())
        .setFailureModeAllow(false)
        .setProcessingMode(ProcessingMode.newBuilder()
            .setRequestBodyMode(ProcessingMode.BodySendMode.NONE)
            .setResponseHeaderMode(ProcessingMode.HeaderSendMode.SEND)
            .setResponseBodyMode(ProcessingMode.BodySendMode.GRPC)
            .setResponseTrailerMode(ProcessingMode.HeaderSendMode.SEND)
            .build())
        .build();
    ConfigOrError<ExternalProcessorFilterConfig> configOrError =
        provider.parseFilterConfig(Any.pack(proto), filterContext);
    assertThat(configOrError.errorDetail).isNull();
    ExternalProcessorFilterConfig filterConfig = configOrError.config;

    final CountDownLatch headersHandledLatch = new CountDownLatch(1);
    final CountDownLatch extProcErrorLatch = new CountDownLatch(1);
    final AtomicReference<StreamObserver<ProcessingResponse>> extProcResponseObserverRef =
        new AtomicReference<>();

    ExternalProcessorGrpc.ExternalProcessorImplBase extProcImpl =
        new ExternalProcessorGrpc.ExternalProcessorImplBase() {
          @Override
          public StreamObserver<ProcessingRequest> process(
              StreamObserver<ProcessingResponse> responseObserver) {
            extProcResponseObserverRef.set(responseObserver);
            return new StreamObserver<ProcessingRequest>() {
              @Override
              public void onNext(ProcessingRequest request) {
                if (request.hasRequestHeaders()) {
                  synchronized (responseObserver) {
                    responseObserver.onNext(ProcessingResponse.newBuilder()
                        .setRequestHeaders(HeadersResponse.newBuilder().build())
                        .build());
                  }
                  headersHandledLatch.countDown();
                }
              }

              @Override
              public void onError(Throwable t) {
                extProcErrorLatch.countDown();
              }

              @Override
              public void onCompleted() {}
            };
          }
        };
    grpcCleanup.register(InProcessServerBuilder.forName(extProcServerName)
        .addService(extProcImpl)
        .directExecutor()
        .build().start());

    CachedChannelManager channelManager = new CachedChannelManager(config ->
        grpcCleanup.register(
            InProcessChannelBuilder.forName(extProcServerName).directExecutor().build()));

    ExternalProcessorClientInterceptor interceptor = new ExternalProcessorClientInterceptor(
        filterConfig, channelManager, scheduler, FAKE_CONTEXT);

    dataPlaneServiceRegistry.addService(ServerServiceDefinition.builder("test.TestService")
        .addMethod(METHOD_BIDI_STREAMING, ServerCalls.asyncBidiStreamingCall(
            new ServerCalls.BidiStreamingMethod<String, String>() {
              @Override
              public StreamObserver<String> invoke(StreamObserver<String> responseObserver) {
                return new StreamObserver<String>() {
                  @Override
                  public void onNext(String value) {}

                  @Override
                  public void onError(Throwable t) {}

                  @Override
                  public void onCompleted() {}
                };
              }
            }))
        .build());

    ManagedChannel dataPlaneChannel = grpcCleanup.register(
        InProcessChannelBuilder.forName(dataPlaneServerName).directExecutor().build());

    final AtomicReference<Status> appReceivedStatus = new AtomicReference<>();
    final CountDownLatch appCloseLatch = new CountDownLatch(1);
    ClientCall.Listener<String> appListener = new ClientCall.Listener<String>() {
      @Override
      public void onClose(Status status, Metadata trailers) {
        appReceivedStatus.set(status);
        appCloseLatch.countDown();
      }
    };

    CallOptions callOptions = DEFAULT_CALL_OPTIONS.withExecutor(MoreExecutors.directExecutor());
    ClientCall<String, String> proxyCall =
        interceptCall(interceptor, METHOD_BIDI_STREAMING, callOptions, dataPlaneChannel);
    proxyCall.start(appListener, new Metadata());
    proxyCall.request(1);

    assertThat(headersHandledLatch.await(5, TimeUnit.SECONDS)).isTrue();

    // Ext-proc sends response drain_complete without ever requesting a drain.
    synchronized (extProcResponseObserverRef.get()) {
      extProcResponseObserverRef.get().onNext(ProcessingResponse.newBuilder()
          .setResponseBody(BodyResponse.newBuilder()
              .setResponse(CommonResponse.newBuilder()
                  .setBodyMutation(BodyMutation.newBuilder()
                      .setStreamedResponse(StreamedBodyResponse.newBuilder()
                          .setDrainComplete(true)
                          .build())
                      .build())
                  .build())
              .build())
          .build());
    }

    assertThat(appCloseLatch.await(5, TimeUnit.SECONDS)).isTrue();
    assertThat(extProcErrorLatch.await(5, TimeUnit.SECONDS)).isTrue();
    assertThat(appReceivedStatus.get().getCode()).isEqualTo(Status.Code.INTERNAL);
    assertThat(appReceivedStatus.get().getCause()).isNotNull();
    assertThat(appReceivedStatus.get().getCause().getMessage())
        .contains("Received unexpected response drain_complete");

    proxyCall.cancel("Cleanup", null);
    channelManager.close();
  }

  // --- Category 15: Inbound Backpressure (request(n) / pendingRequests) ---

  @Test
  @SuppressWarnings("unchecked")
  public void givenObservabilityTrue_whenExtProcBusy_thenAppRequestsBuffered()
      throws Exception {
    ExternalProcessor proto = ExternalProcessor.newBuilder()
        .setGrpcService(GrpcService.newBuilder()
            .setGoogleGrpc(GrpcService.GoogleGrpc.newBuilder()
                .setTargetUri("in-process:///" + extProcServerName)
                .addChannelCredentialsPlugin(Any.newBuilder()
                    .setTypeUrl("type.googleapis.com/envoy.extensions.grpc_service." 
                + "channel_credentials.insecure.v3.InsecureCredentials")
                    .build())
                .build())
            .build())
        .setObservabilityMode(true)
        .build();
    ConfigOrError<ExternalProcessorFilterConfig> configOrError =
        provider.parseFilterConfig(Any.pack(proto), filterContext);
    assertThat(configOrError.errorDetail).isNull();
    ExternalProcessorFilterConfig filterConfig = configOrError.config;

    // External Processor Server
    ExternalProcessorGrpc.ExternalProcessorImplBase extProcImpl;
    extProcImpl = new ExternalProcessorGrpc.ExternalProcessorImplBase() {
      @Override
      @SuppressWarnings("unchecked")
      public StreamObserver<ProcessingRequest> process(
          StreamObserver<ProcessingResponse> responseObserver) {
        ((ServerCallStreamObserver<ProcessingResponse>) responseObserver).request(100);
        return new StreamObserver<ProcessingRequest>() {
          @Override
          public void onNext(ProcessingRequest request) {
          }

          @Override
          public void onError(Throwable t) {
          }

          @Override
          public void onCompleted() {
          }
        };
      }
    };
    grpcCleanup.register(InProcessServerBuilder.forName(extProcServerName)
        .addService(extProcImpl)
        .directExecutor()
        .build().start());

    final AtomicBoolean sidecarReady = new AtomicBoolean(true);
    final AtomicReference<ClientCall.Listener<ProcessingResponse>> sidecarListenerRef =
        new AtomicReference<>();
    CachedChannelManager channelManager = new CachedChannelManager(config -> {
      return grpcCleanup.register(
          InProcessChannelBuilder.forName(extProcServerName)
              .directExecutor()
              .intercept(new ClientInterceptor() {
                @Override
                public <ReqT, RespT> ClientCall<ReqT, RespT> interceptCall(
                    MethodDescriptor<ReqT, RespT> method, CallOptions callOptions, Channel next) {
                  return new io.grpc.ForwardingClientCall.SimpleForwardingClientCall<
                      ReqT, RespT>(next.newCall(method, callOptions)) {
                    @Override
                    public void start(Listener<RespT> responseListener, Metadata headers) {
                      sidecarListenerRef.set((Listener<ProcessingResponse>) responseListener);
                      super.start(responseListener, headers);
                    }

                    @Override
                    public boolean isReady() {
                      return sidecarReady.get();
                    }
                  };
                }
              })
              .build());
    });

    ExternalProcessorClientInterceptor interceptor = new ExternalProcessorClientInterceptor(
        filterConfig, channelManager, scheduler, FAKE_CONTEXT);

    final AtomicInteger dataPlaneRequestCount = new AtomicInteger(0);
    dataPlaneServiceRegistry.addService(ServerServiceDefinition.builder("test.TestService")
        .addMethod(METHOD_SAY_HELLO, ServerCalls.asyncBidiStreamingCall(
            new ServerCalls.BidiStreamingMethod<String, String>() {
              @Override
              public StreamObserver<String> invoke(StreamObserver<String> responseObserver) {
                return new StreamObserver<String>() {
                  @Override
                  public void onNext(String value) {
                  }

                  @Override
                  public void onError(Throwable t) {
                  }

                  @Override
                  public void onCompleted() {
                    responseObserver.onCompleted();
                  }
                };
              }
            }))
        .build());

    ManagedChannel dataPlaneChannel = grpcCleanup.register(
        InProcessChannelBuilder.forName(dataPlaneServerName)
            .directExecutor()
            .intercept(new ClientInterceptor() {
                @Override
                public <ReqT, RespT> ClientCall<ReqT, RespT> interceptCall(
                    MethodDescriptor<ReqT, RespT> method, CallOptions callOptions, Channel next) {
                  return new io.grpc.ForwardingClientCall.SimpleForwardingClientCall<ReqT, RespT>(
                      next.newCall(method, callOptions)) {
                    @Override
                    public void request(int numMessages) {
                      dataPlaneRequestCount.addAndGet(numMessages);
                      super.request(numMessages);
                    }
                  };
                }
            })
            .build());

    CallOptions callOptions = DEFAULT_CALL_OPTIONS.withExecutor(MoreExecutors.directExecutor());
    ClientCall<String, String> proxyCall =
        interceptCall(interceptor, METHOD_SAY_HELLO, callOptions, dataPlaneChannel);
    proxyCall.start(new ClientCall.Listener<String>() {}, new Metadata());

    // Wait for sidecar call to start
    long startTime = System.currentTimeMillis();
    while (sidecarListenerRef.get() == null && System.currentTimeMillis() - startTime < 5000) {
      Thread.sleep(10);
    }
    assertThat(sidecarListenerRef.get()).isNotNull();

    // Sidecar is busy
    sidecarReady.set(false);
    assertThat(proxyCall.isReady()).isFalse();

    proxyCall.request(5);

    // Verify data plane call NOT requested yet (due to observability mode and sidecar busy)
    assertThat(dataPlaneRequestCount.get()).isEqualTo(0);

    // Sidecar becomes ready
    sidecarReady.set(true);
    sidecarListenerRef.get().onReady();

    // After sidecar becomes ready, pending requests should be drained to data plane.
    assertThat(dataPlaneRequestCount.get()).isEqualTo(5);
    assertThat(proxyCall.isReady()).isTrue();
    
    proxyCall.cancel("Cleanup", null);
    channelManager.close();
  }

  @Test
  @SuppressWarnings("unchecked")
  public void givenResponseDrainActive_whenAppRequestsMessages_thenRequestsBuffered()
      throws Exception {
    ExternalProcessor proto = ExternalProcessor.newBuilder()
        .setGrpcService(GrpcService.newBuilder()
            .setGoogleGrpc(GrpcService.GoogleGrpc.newBuilder()
                .setTargetUri("in-process:///" + extProcServerName)
                .addChannelCredentialsPlugin(Any.newBuilder()
                    .setTypeUrl("type.googleapis.com/envoy.extensions.grpc_service." 
                + "channel_credentials.insecure.v3.InsecureCredentials")
                    .build())
                .build())
            .build())
        .setProcessingMode(ProcessingMode.newBuilder()
            .setResponseBodyMode(ProcessingMode.BodySendMode.GRPC)
            .setResponseTrailerMode(ProcessingMode.HeaderSendMode.SEND)
            .build())
        .build();
    ConfigOrError<ExternalProcessorFilterConfig> configOrError =
        provider.parseFilterConfig(Any.pack(proto), filterContext);
    assertThat(configOrError.errorDetail).isNull();
    ExternalProcessorFilterConfig filterConfig = configOrError.config;

    final CountDownLatch drainSentLatch = new CountDownLatch(1);
    final CountDownLatch headersReceivedLatch = new CountDownLatch(1);
    final CountDownLatch sendDrainLatch = new CountDownLatch(1);
    final CountDownLatch filterSentDrainCompleteLatch = new CountDownLatch(1);
    final AtomicReference<StreamObserver<ProcessingResponse>> responseObserverRef =
        new AtomicReference<>();
    // External Processor Server
    ExternalProcessorGrpc.ExternalProcessorImplBase extProcImpl;
    extProcImpl = new ExternalProcessorGrpc.ExternalProcessorImplBase() {
      @Override
      @SuppressWarnings("unchecked")
      public StreamObserver<ProcessingRequest> process(
          final StreamObserver<ProcessingResponse> responseObserver) {
        responseObserverRef.set(responseObserver);
        ((ServerCallStreamObserver<ProcessingResponse>) responseObserver).request(100);
        return new StreamObserver<ProcessingRequest>() {
          @Override
          public void onNext(ProcessingRequest request) {
            if (request.hasRequestHeaders()) {
              headersReceivedLatch.countDown();
              new Thread(() -> {
                try {
                  sendDrainLatch.await();
                  synchronized (responseObserver) {
                    responseObserver.onNext(ProcessingResponse.newBuilder()
                        .setRequestHeaders(HeadersResponse.newBuilder().build())
                        .setRequestDrainResponses(true)
                        .build());
                  }
                  drainSentLatch.countDown();
                } catch (InterruptedException e) {
                  Thread.currentThread().interrupt();
                }
              }).start();
            } else if (request.hasResponseBody()) {
              if (request.getResponseBody().getDrainComplete()) {
                filterSentDrainCompleteLatch.countDown();
              }
            }
          }

          @Override
          public void onError(Throwable t) {
          }

          @Override
          public void onCompleted() {
          }
        };
      }
    };
    grpcCleanup.register(InProcessServerBuilder.forName(extProcServerName)
        .addService(extProcImpl)
        .directExecutor()
        .build().start());

    CachedChannelManager channelManager = new CachedChannelManager(config -> {
      return grpcCleanup.register(
          InProcessChannelBuilder.forName(extProcServerName).directExecutor().build());
    });

    ExternalProcessorClientInterceptor interceptor = new ExternalProcessorClientInterceptor(
        filterConfig, channelManager, scheduler, FAKE_CONTEXT);

    dataPlaneServiceRegistry.addService(ServerServiceDefinition.builder("test.TestService")
        .addMethod(METHOD_SAY_HELLO, ServerCalls.asyncUnaryCall(
            (request, responseObserver) -> {
              responseObserver.onNext("Hello " + request);
              responseObserver.onCompleted();
            }))
        .build());

    final AtomicInteger dataPlaneRequestCount = new AtomicInteger(0);
    ManagedChannel dataPlaneChannel = grpcCleanup.register(
        InProcessChannelBuilder.forName(dataPlaneServerName)
            .directExecutor()
            .intercept(new ClientInterceptor() {
                @Override
                public <ReqT, RespT> ClientCall<ReqT, RespT> interceptCall(
                    MethodDescriptor<ReqT, RespT> method, CallOptions callOptions, Channel next) {
                  return new io.grpc.ForwardingClientCall.SimpleForwardingClientCall<ReqT, RespT>(
                      next.newCall(method, callOptions)) {
                    @Override
                    public void request(int numMessages) {
                      dataPlaneRequestCount.addAndGet(numMessages);
                      super.request(numMessages);
                    }
                  };
                }
            })
            .build());

    CallOptions callOptions = DEFAULT_CALL_OPTIONS.withExecutor(MoreExecutors.directExecutor());
    ClientCall<String, String> proxyCall =
        interceptCall(interceptor, METHOD_SAY_HELLO, callOptions, dataPlaneChannel);
    proxyCall.start(new ClientCall.Listener<String>() {}, new Metadata());
    
    // Wait for headers to reach mock server
    assertThat(headersReceivedLatch.await(5, TimeUnit.SECONDS)).isTrue();

    // App requests messages early (before drain is received)
    proxyCall.request(3);

    // Now trigger drain
    sendDrainLatch.countDown();

    // Wait for drain to be processed
    assertThat(drainSentLatch.await(5, TimeUnit.SECONDS)).isTrue();
    // proxyCall.isReady() should remain true during response drain (request path is NOT draining)
    assertThat(proxyCall.isReady()).isTrue();

    // Verify requests are buffered and not sent to data plane
    assertThat(dataPlaneRequestCount.get()).isEqualTo(0);

    // Wait for filter to send drain_complete to mock server
    assertThat(filterSentDrainCompleteLatch.await(5, TimeUnit.SECONDS)).isTrue();

    // Echo drain_complete back to filter to complete handshake
    synchronized (responseObserverRef.get()) {
      responseObserverRef.get().onNext(ProcessingResponse.newBuilder()
          .setResponseBody(BodyResponse.newBuilder()
              .setResponse(CommonResponse.newBuilder()
                  .setBodyMutation(BodyMutation.newBuilder()
                      .setStreamedResponse(StreamedBodyResponse.newBuilder()
                          .setDrainComplete(true)
                          .build())
                      .build())
                  .build())
              .build())
          .build());
    }

    // Verify requests are now drained to data plane
    assertThat(dataPlaneRequestCount.get()).isEqualTo(3);
    
    proxyCall.cancel("Cleanup", null);
    channelManager.close();
  }

  @Test
  @SuppressWarnings("unchecked")
  public void givenRequestDrainActive_whenAppRequestsMessages_thenRequestsDrained()
      throws Exception {
    ExternalProcessor proto = ExternalProcessor.newBuilder()
        .setGrpcService(GrpcService.newBuilder()
            .setGoogleGrpc(GrpcService.GoogleGrpc.newBuilder()
                .setTargetUri("in-process:///" + extProcServerName)
                .addChannelCredentialsPlugin(Any.newBuilder()
                    .setTypeUrl("type.googleapis.com/envoy.extensions.grpc_service." 
                + "channel_credentials.insecure.v3.InsecureCredentials")
                    .build())
                .build())
            .build())
        .setProcessingMode(ProcessingMode.newBuilder()
            .setRequestBodyMode(ProcessingMode.BodySendMode.GRPC)
            .setRequestTrailerMode(ProcessingMode.HeaderSendMode.SEND)
            .build())
        .build();
    ConfigOrError<ExternalProcessorFilterConfig> configOrError =
        provider.parseFilterConfig(Any.pack(proto), filterContext);
    assertThat(configOrError.errorDetail).isNull();
    ExternalProcessorFilterConfig filterConfig = configOrError.config;

    final CountDownLatch drainSentLatch = new CountDownLatch(1);
    final CountDownLatch headersReceivedLatch = new CountDownLatch(1);
    final CountDownLatch sendDrainLatch = new CountDownLatch(1);
    final CountDownLatch filterSentDrainCompleteLatch = new CountDownLatch(1);
    final AtomicReference<StreamObserver<ProcessingResponse>> responseObserverRef =
        new AtomicReference<>();
    // External Processor Server
    ExternalProcessorGrpc.ExternalProcessorImplBase extProcImpl;
    extProcImpl = new ExternalProcessorGrpc.ExternalProcessorImplBase() {
      @Override
      @SuppressWarnings("unchecked")
      public StreamObserver<ProcessingRequest> process(
          final StreamObserver<ProcessingResponse> responseObserver) {
        responseObserverRef.set(responseObserver);
        ((ServerCallStreamObserver<ProcessingResponse>) responseObserver).request(100);
        return new StreamObserver<ProcessingRequest>() {
          @Override
          public void onNext(ProcessingRequest request) {
            if (request.hasRequestHeaders()) {
              headersReceivedLatch.countDown();
              new Thread(() -> {
                try {
                  sendDrainLatch.await();
                  synchronized (responseObserver) {
                    responseObserver.onNext(ProcessingResponse.newBuilder()
                        .setRequestHeaders(HeadersResponse.newBuilder().build())
                        .setRequestDrainRequests(true)
                        .build());
                  }
                  drainSentLatch.countDown();
                } catch (InterruptedException e) {
                  Thread.currentThread().interrupt();
                }
              }).start();
            } else if (request.hasRequestBody()) {
              if (request.getRequestBody().getDrainComplete()) {
                filterSentDrainCompleteLatch.countDown();
              }
            }
          }

          @Override
          public void onError(Throwable t) {
          }

          @Override
          public void onCompleted() {
          }
        };
      }
    };
    grpcCleanup.register(InProcessServerBuilder.forName(extProcServerName)
        .addService(extProcImpl)
        .directExecutor()
        .build().start());

    CachedChannelManager channelManager = new CachedChannelManager(config -> {
      return grpcCleanup.register(
          InProcessChannelBuilder.forName(extProcServerName).directExecutor().build());
    });

    dataPlaneServiceRegistry.addService(ServerServiceDefinition.builder("test.TestService")
        .addMethod(METHOD_SAY_HELLO, ServerCalls.asyncUnaryCall(
            (request, responseObserver) -> {
              responseObserver.onNext("Hello " + request);
              responseObserver.onCompleted();
            }))
        .build());

    final AtomicInteger dataPlaneRequestCount = new AtomicInteger();
    ExternalProcessorClientInterceptor interceptor = new ExternalProcessorClientInterceptor(
        filterConfig, channelManager, scheduler, FAKE_CONTEXT);

    ManagedChannel dataPlaneChannel = grpcCleanup.register(
        InProcessChannelBuilder.forName(dataPlaneServerName)
            .directExecutor()
            .intercept(new ClientInterceptor() {
                @Override
                public <ReqT, RespT> ClientCall<ReqT, RespT> interceptCall(
                    MethodDescriptor<ReqT, RespT> method, CallOptions callOptions, Channel next) {
                  return new io.grpc.ForwardingClientCall.SimpleForwardingClientCall<ReqT, RespT>(
                      next.newCall(method, callOptions)) {
                    @Override
                    public void request(int numMessages) {
                      dataPlaneRequestCount.addAndGet(numMessages);
                      super.request(numMessages);
                    }
                  };
                }
            })
            .build());

    CallOptions callOptions = DEFAULT_CALL_OPTIONS.withExecutor(MoreExecutors.directExecutor());
    ClientCall<String, String> proxyCall =
        interceptCall(interceptor, METHOD_SAY_HELLO, callOptions, dataPlaneChannel);
    ClientCall.Listener<String> mockListener = Mockito.mock(ClientCall.Listener.class);
    proxyCall.start(mockListener, new Metadata());
    
    // Wait for headers to reach mock server
    assertThat(headersReceivedLatch.await(5, TimeUnit.SECONDS)).isTrue();

    // App requests messages early (before drain is received)
    proxyCall.request(3);

    // Verify requests are buffered and not sent to data plane yet (call is IDLE)
    assertThat(dataPlaneRequestCount.get()).isEqualTo(0);

    // Now trigger drain (which also activates the call)
    sendDrainLatch.countDown();

    // Wait for drain to be processed
    assertThat(drainSentLatch.await(5, TimeUnit.SECONDS)).isTrue();

    // Verify requests are now drained to data plane (request drain does not block response path)
    assertThat(dataPlaneRequestCount.get()).isEqualTo(3);

    // Verify onReady was NOT called because request path is draining
    Mockito.verify(mockListener, Mockito.never()).onReady();
    
    // Wait for filter to send drain_complete to mock server
    assertThat(filterSentDrainCompleteLatch.await(5, TimeUnit.SECONDS)).isTrue();

    // Echo drain_complete back to filter to complete handshake
    synchronized (responseObserverRef.get()) {
      responseObserverRef.get().onNext(ProcessingResponse.newBuilder()
          .setRequestBody(BodyResponse.newBuilder()
              .setResponse(CommonResponse.newBuilder()
                  .setBodyMutation(BodyMutation.newBuilder()
                      .setStreamedResponse(StreamedBodyResponse.newBuilder()
                          .setDrainComplete(true)
                          .build())
                      .build())
                  .build())
              .build())
          .build());
    }

    // Verify onReady IS now called after request drain completes
    Mockito.verify(mockListener, Mockito.timeout(5000)).onReady();

    proxyCall.cancel("Cleanup", null);
    channelManager.close();
  }

  @Test
  @SuppressWarnings("unchecked")
  public void givenBufferedRequests_whenExtProcStreamBecomesReady_thenDataPlaneDrained()
      throws Exception {
    ExternalProcessor proto = ExternalProcessor.newBuilder()
        .setGrpcService(GrpcService.newBuilder()
            .setGoogleGrpc(GrpcService.GoogleGrpc.newBuilder()
                .setTargetUri("in-process:///" + extProcServerName)
                .addChannelCredentialsPlugin(Any.newBuilder()
                    .setTypeUrl("type.googleapis.com/envoy.extensions.grpc_service." 
                + "channel_credentials.insecure.v3.InsecureCredentials")
                    .build())
                .build())
            .build())
        .setObservabilityMode(true)
        .build();
    ConfigOrError<ExternalProcessorFilterConfig> configOrError =
        provider.parseFilterConfig(Any.pack(proto), filterContext);
    assertThat(configOrError.errorDetail).isNull();
    ExternalProcessorFilterConfig filterConfig = configOrError.config;

    // External Processor Server
    ExternalProcessorGrpc.ExternalProcessorImplBase extProcImpl;
    extProcImpl = new ExternalProcessorGrpc.ExternalProcessorImplBase() {
      @Override
      @SuppressWarnings("unchecked")
      public StreamObserver<ProcessingRequest> process(
          final StreamObserver<ProcessingResponse> responseObserver) {
        ((ServerCallStreamObserver<ProcessingResponse>) responseObserver).request(100);
        return new StreamObserver<ProcessingRequest>() {
          @Override
          public void onNext(ProcessingRequest request) {
            if (request.hasRequestHeaders()) {
              responseObserver.onNext(ProcessingResponse.newBuilder()
                  .setRequestHeaders(HeadersResponse.newBuilder().build())
                  .build());
            }
          }

          @Override
          public void onError(Throwable t) {
          }

          @Override
          public void onCompleted() {
          }
        };
      }
    };
    grpcCleanup.register(InProcessServerBuilder.forName(extProcServerName)
        .addService(extProcImpl)
        .directExecutor()
        .build().start());

    final AtomicBoolean sidecarReady = new AtomicBoolean(true);
    final AtomicReference<ClientCall.Listener<ProcessingResponse>> sidecarListenerRef =
        new AtomicReference<>();
    CachedChannelManager channelManager = new CachedChannelManager(config -> {
      return grpcCleanup.register(
          InProcessChannelBuilder.forName(extProcServerName)
              .directExecutor()
              .intercept(new ClientInterceptor() {
                @Override
                public <ReqT, RespT> ClientCall<ReqT, RespT> interceptCall(
                    MethodDescriptor<ReqT, RespT> method, CallOptions callOptions, Channel next) {
                  return new io.grpc.ForwardingClientCall.SimpleForwardingClientCall<
                      ReqT, RespT>(next.newCall(method, callOptions)) {
                    @Override
                    public void start(Listener<RespT> responseListener, Metadata headers) {
                      sidecarListenerRef.set((Listener<ProcessingResponse>) responseListener);
                      super.start(responseListener, headers);
                    }

                    @Override
                    public boolean isReady() {
                      return sidecarReady.get();
                    }
                  };
                }
              })
              .build());
    });

    ExternalProcessorClientInterceptor interceptor = new ExternalProcessorClientInterceptor(
        filterConfig, channelManager, scheduler, FAKE_CONTEXT);

    dataPlaneServiceRegistry.addService(ServerServiceDefinition.builder("test.TestService")
        .addMethod(METHOD_SAY_HELLO, ServerCalls.asyncUnaryCall(
            (request, responseObserver) -> {
              responseObserver.onNext("Hello " + request);
              responseObserver.onCompleted();
            }))
        .build());

    final AtomicInteger dataPlaneRequestCount = new AtomicInteger(0);
    ManagedChannel dataPlaneChannel = grpcCleanup.register(
        InProcessChannelBuilder.forName(dataPlaneServerName)
            .directExecutor()
            .intercept(new ClientInterceptor() {
                @Override
                public <ReqT, RespT> ClientCall<ReqT, RespT> interceptCall(
                    MethodDescriptor<ReqT, RespT> method, CallOptions callOptions, Channel next) {
                  return new io.grpc.ForwardingClientCall.SimpleForwardingClientCall<ReqT, RespT>(
                      next.newCall(method, callOptions)) {
                    @Override
                    public void request(int numMessages) {
                      dataPlaneRequestCount.addAndGet(numMessages);
                      super.request(numMessages);
                    }
                  };
                }
            })
            .build());

    CallOptions callOptions = DEFAULT_CALL_OPTIONS.withExecutor(MoreExecutors.directExecutor());
    ClientCall<String, String> proxyCall =
        interceptCall(interceptor, METHOD_SAY_HELLO, callOptions, dataPlaneChannel);
    proxyCall.start(new ClientCall.Listener<String>() {}, new Metadata());

    // Wait for sidecar call to start
    long startTime = System.currentTimeMillis();
    while (sidecarListenerRef.get() == null && System.currentTimeMillis() - startTime < 5000) {
      Thread.sleep(10);
    }
    assertThat(sidecarListenerRef.get()).isNotNull();

    // Sidecar is busy initially
    sidecarReady.set(false);
    
    // Request from application
    proxyCall.request(10);
    assertThat(dataPlaneRequestCount.get()).isEqualTo(0);

    // Sidecar becomes ready
    sidecarReady.set(true);
    sidecarListenerRef.get().onReady();

    // Verify buffered request drained
    assertThat(dataPlaneRequestCount.get()).isEqualTo(10);
    assertThat(proxyCall.isReady()).isTrue();
    
    proxyCall.cancel("Cleanup", null);
    channelManager.close();
  }

  @Test
  @SuppressWarnings("unchecked")
  public void givenNoRequestDrain_whenExtProcStreamCompletesNormally_thenTreatsAsNonOkAndCallFails()
      throws Exception {
    ExternalProcessor proto = ExternalProcessor.newBuilder()
        .setFailureModeAllow(false) // Fail closed
        .setGrpcService(GrpcService.newBuilder()
            .setGoogleGrpc(GrpcService.GoogleGrpc.newBuilder()
                .setTargetUri("in-process:///" + extProcServerName)
                .addChannelCredentialsPlugin(Any.newBuilder()
                    .setTypeUrl("type.googleapis.com/envoy.extensions.grpc_service." 
                + "channel_credentials.insecure.v3.InsecureCredentials")
                    .build())
                .build())
            .build())
        .setProcessingMode(ProcessingMode.newBuilder()
            .setRequestBodyMode(ProcessingMode.BodySendMode.GRPC)
            .build())
        .build();
    ConfigOrError<ExternalProcessorFilterConfig> configOrError =
        provider.parseFilterConfig(Any.pack(proto), filterContext);
    assertThat(configOrError.errorDetail).isNull();
    ExternalProcessorFilterConfig filterConfig = configOrError.config;

    // External Processor Server completes normally without sending request_drain = true
    ExternalProcessorGrpc.ExternalProcessorImplBase extProcImpl;
    extProcImpl = new ExternalProcessorGrpc.ExternalProcessorImplBase() {
      @Override
      @SuppressWarnings("unchecked")
      public StreamObserver<ProcessingRequest> process(
          final StreamObserver<ProcessingResponse> responseObserver) {
        ((ServerCallStreamObserver<ProcessingResponse>) responseObserver).request(100);
        return new StreamObserver<ProcessingRequest>() {
          @Override
          public void onNext(ProcessingRequest request) {
            if (request.hasRequestHeaders()) {
              // Immediately complete the stream from server side without drain
              responseObserver.onCompleted();
            }
          }

          @Override
          public void onError(Throwable t) {
          }

          @Override
          public void onCompleted() {
          }
        };
      }
    };
    grpcCleanup.register(InProcessServerBuilder.forName(extProcServerName)
        .addService(extProcImpl)
        .directExecutor()
        .build().start());

    CachedChannelManager channelManager = new CachedChannelManager(config -> {
      return grpcCleanup.register(
          InProcessChannelBuilder.forName(extProcServerName).directExecutor().build());
    });

    ExternalProcessorClientInterceptor interceptor = new ExternalProcessorClientInterceptor(
        filterConfig, channelManager, scheduler, FAKE_CONTEXT);

    dataPlaneServiceRegistry.addService(ServerServiceDefinition.builder("test.TestService")
        .addMethod(METHOD_SAY_HELLO, ServerCalls.asyncUnaryCall(
            (request, responseObserver) -> {
              responseObserver.onNext("Hello " + request);
              responseObserver.onCompleted();
            }))
        .build());

    ManagedChannel dataPlaneChannel = grpcCleanup.register(
        InProcessChannelBuilder.forName(dataPlaneServerName)
            .directExecutor()
            .build());

    final CountDownLatch callCompletedLatch = new CountDownLatch(1);
    final AtomicReference<Status> closedStatus = new AtomicReference<>();
    CallOptions callOptions = DEFAULT_CALL_OPTIONS.withExecutor(MoreExecutors.directExecutor());
    ClientCall<String, String> proxyCall =
        interceptCall(interceptor, METHOD_SAY_HELLO, callOptions, dataPlaneChannel);
    proxyCall.start(new ClientCall.Listener<String>() {
      @Override
      public void onClose(Status status, Metadata trailers) {
        closedStatus.set(status);
        callCompletedLatch.countDown();
      }
    }, new Metadata());

    proxyCall.request(1);
    proxyCall.sendMessage("hello");
    proxyCall.halfClose();

    assertThat(callCompletedLatch.await(5, TimeUnit.SECONDS)).isTrue();
    assertThat(closedStatus.get().getCode()).isEqualTo(Status.Code.INTERNAL);
    assertThat(closedStatus.get().getDescription()).contains("External processor stream failed");

    channelManager.close();
  }

  // --- Category 16: Error Handling & Security ---

  @Test
  @SuppressWarnings("FutureReturnValueIgnored")
  public void givenPendingData_whenImmediateResponseReceived_thenDiscardsBufferedDataAndCloses()
      throws Exception {
    final String uniqueExtProcServerName = InProcessServerBuilder.generateName();
    final String uniqueDataPlaneServerName = InProcessServerBuilder.generateName();
    final List<String> appEvents = Collections.synchronizedList(new ArrayList<>());
    final CountDownLatch finishLatch = new CountDownLatch(1);
    final CountDownLatch extProcCompletedLatch = new CountDownLatch(1);
    final ExecutorService sidecarResponseExecutor = Executors.newSingleThreadExecutor();
    final Metadata.Key<String> immediateKey =
        Metadata.Key.of("x-immediate-header", Metadata.ASCII_STRING_MARSHALLER);
    final AtomicReference<Metadata> appTrailers = new AtomicReference<>();

    ExternalProcessorGrpc.ExternalProcessorImplBase extProcImpl;
    extProcImpl = new ExternalProcessorGrpc.ExternalProcessorImplBase() {
      @Override
      public StreamObserver<ProcessingRequest> process(
          final StreamObserver<ProcessingResponse> responseObserver) {
        ((ServerCallStreamObserver<ProcessingResponse>) responseObserver).request(100);
        return new StreamObserver<ProcessingRequest>() {
          @Override
          public void onNext(ProcessingRequest request) {
            sidecarResponseExecutor.submit(() -> {
              synchronized (responseObserver) {
                if (request.hasRequestHeaders()) {
                  responseObserver.onNext(ProcessingResponse.newBuilder()
                      .setRequestHeaders(HeadersResponse.newBuilder()
                          .setResponse(CommonResponse.newBuilder().build())
                          .build())
                      .build());
                } else if (request.hasResponseHeaders()) {
                  try {
                    Thread.sleep(500);
                  } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                  }
                  responseObserver.onNext(ProcessingResponse.newBuilder()
                      .setImmediateResponse(ImmediateResponse.newBuilder()
                          .setGrpcStatus(
                              io.envoyproxy.envoy.service.ext_proc.v3.GrpcStatus.newBuilder()
                                  .setStatus(Status.UNAUTHENTICATED.getCode().value())
                                  .build())
                          .setDetails("Immediate Auth Failure")
                          .setHeaders(
                              io.envoyproxy.envoy.service.ext_proc.v3.HeaderMutation.newBuilder()
                                  .addSetHeaders(
                                      io.envoyproxy.envoy.config.core.v3.HeaderValueOption
                                          .newBuilder()
                                          .setHeader(
                                              io.envoyproxy.envoy.config.core.v3.HeaderValue
                                                  .newBuilder()
                                                  .setKey("x-immediate-header")
                                                  .setValue("true")
                                                  .build())
                                          .build())
                                  .build())
                          .build())
                      .build());
                  responseObserver.onCompleted();
                }
              }
            });
          }

          @Override
          public void onError(Throwable t) {
          }

          @Override
          public void onCompleted() {
            extProcCompletedLatch.countDown();
          }
        };
      }
    };

    grpcCleanup.register(InProcessServerBuilder.forName(uniqueExtProcServerName)
        .addService(extProcImpl).directExecutor().build().start());

    CachedChannelManager channelManager = new CachedChannelManager(config -> {
      return grpcCleanup.register(
          InProcessChannelBuilder.forName(uniqueExtProcServerName).directExecutor().build());
    });

    ExternalProcessorFilter filter = new ExternalProcessorFilter(FAKE_CONTEXT, channelManager);
    ExternalProcessor proto = createBaseProto(extProcServerName)
        .setProcessingMode(ProcessingMode.newBuilder()
            .setRequestBodyMode(ProcessingMode.BodySendMode.NONE)
            .setResponseHeaderMode(ProcessingMode.HeaderSendMode.SEND)
            .build())
        .build();
    ConfigOrError<ExternalProcessorFilterConfig> configOrError =
        provider.parseFilterConfig(Any.pack(proto), filterContext);
    ExternalProcessorFilterConfig filterConfig = configOrError.config;

    ClientInterceptor interceptor = filter.buildClientInterceptor(filterConfig, null, scheduler);

    MutableHandlerRegistry dataPlaneRegistry = new MutableHandlerRegistry();
    dataPlaneRegistry.addService(ServerServiceDefinition.builder("test.TestService")
        .addMethod(METHOD_SAY_HELLO, (call, headers) -> {
          call.sendHeaders(new Metadata());
          call.request(1);
          return new ServerCall.Listener<String>() {
            @Override
            public void onMessage(String message) {
              call.sendMessage("server-response");
              call.close(Status.OK, new Metadata());
            }
          };
        })
        .build());

    grpcCleanup.register(InProcessServerBuilder.forName(uniqueDataPlaneServerName)
        .fallbackHandlerRegistry(dataPlaneRegistry)
        .executor(Executors.newSingleThreadExecutor())
        .build().start());

    ManagedChannel channel =
        grpcCleanup.register(
            InProcessChannelBuilder.forName(uniqueDataPlaneServerName).directExecutor().build());
    Channel interceptedChannel = io.grpc.ClientInterceptors.interceptForward(
        channel,
        Arrays.asList(new XdsNameResolver.RawMessageClientInterceptor(), interceptor));

    ClientCall<String, String> call =
        interceptedChannel.newCall(
            METHOD_SAY_HELLO,
            DEFAULT_CALL_OPTIONS.withExecutor(MoreExecutors.directExecutor()));
    call.start(new ClientCall.Listener<String>() {
      @Override
      public void onHeaders(Metadata headers) {
        appEvents.add("HEADERS");
      }

      @Override
      public void onMessage(String message) {
        appEvents.add("MESSAGE");
      }

      @Override
      public void onClose(Status status, Metadata trailers) {
        appEvents.add("CLOSE:" + status.getCode());
        appTrailers.set(trailers);
        finishLatch.countDown();
      }
    }, new Metadata());

    call.request(1);
    call.sendMessage("request-body");
    call.halfClose();

    assertThat(finishLatch.await(5, TimeUnit.SECONDS)).isTrue();
    assertThat(appEvents).containsExactly("CLOSE:UNAUTHENTICATED");
    assertThat(appTrailers.get().get(immediateKey)).isEqualTo("true");
    assertThat(extProcCompletedLatch.await(5, TimeUnit.SECONDS)).isTrue();
    
    sidecarResponseExecutor.shutdown();
    channelManager.close();
  }


  @Test
  @SuppressWarnings("FutureReturnValueIgnored")
  public void
      givenStreamingCall_whenImmediateResponseReceivedDuringRequestStreaming_thenTerminatesCleanly()
      throws Exception {
    final String uniqueExtProcServerName = InProcessServerBuilder.generateName();
    final String uniqueDataPlaneServerName = InProcessServerBuilder.generateName();
    final List<String> appEvents = Collections.synchronizedList(new ArrayList<>());
    final CountDownLatch finishLatch = new CountDownLatch(1);
    final CountDownLatch extProcCompletedLatch = new CountDownLatch(1);
    final ExecutorService sidecarResponseExecutor = Executors.newSingleThreadExecutor();
    final Metadata.Key<String> immediateKey =
        Metadata.Key.of("x-immediate-header", Metadata.ASCII_STRING_MARSHALLER);
    final AtomicReference<Metadata> appTrailers = new AtomicReference<>();
    final AtomicInteger extProcRequestCount = new AtomicInteger(0);

    ExternalProcessorGrpc.ExternalProcessorImplBase extProcImpl =
        new ExternalProcessorGrpc.ExternalProcessorImplBase() {
          @Override
          public StreamObserver<ProcessingRequest> process(
              final StreamObserver<ProcessingResponse> responseObserver) {
            ((ServerCallStreamObserver<ProcessingResponse>) responseObserver).request(100);
            return new StreamObserver<ProcessingRequest>() {
              @Override
              public void onNext(ProcessingRequest request) {
                sidecarResponseExecutor.submit(() -> {
                  synchronized (responseObserver) {
                    if (request.hasRequestHeaders()) {
                      responseObserver.onNext(ProcessingResponse.newBuilder()
                          .setRequestHeaders(HeadersResponse.newBuilder()
                              .setResponse(CommonResponse.newBuilder().build())
                              .build())
                          .build());
                    } else if (request.hasRequestBody()) {
                      int count = extProcRequestCount.incrementAndGet();
                      if (count == 1) {
                        responseObserver.onNext(ProcessingResponse.newBuilder()
                            .setRequestBody(BodyResponse.newBuilder()
                                .setResponse(CommonResponse.newBuilder().build())
                                .build())
                            .build());
                      } else if (count == 2) {
                        try {
                          Thread.sleep(500);
                        } catch (InterruptedException e) {
                          Thread.currentThread().interrupt();
                        }
                        responseObserver.onNext(ProcessingResponse.newBuilder()
                            .setImmediateResponse(ImmediateResponse.newBuilder()
                                .setGrpcStatus(
                                    io.envoyproxy.envoy.service.ext_proc.v3.GrpcStatus.newBuilder()
                                        .setStatus(Status.UNAUTHENTICATED.getCode().value())
                                        .build())
                                .setDetails("Immediate Auth Failure")
                                .setHeaders(
                                    io.envoyproxy.envoy.service.ext_proc.v3.HeaderMutation
                                         .newBuilder()
                                        .addSetHeaders(
                                            io.envoyproxy.envoy.config.core.v3.HeaderValueOption
                                                .newBuilder()
                                                .setHeader(
                                                    io.envoyproxy.envoy.config.core.v3.HeaderValue
                                                        .newBuilder()
                                                        .setKey("x-immediate-header")
                                                        .setValue("true")
                                                        .build())
                                                .build())
                                        .build())
                                .build())
                            .build());
                        responseObserver.onCompleted();
                      }
                    }
                  }
                });
              }

              @Override
              public void onError(Throwable t) {}

              @Override
              public void onCompleted() {
                extProcCompletedLatch.countDown();
              }
            };
          }
        };

    grpcCleanup.register(InProcessServerBuilder.forName(uniqueExtProcServerName)
        .addService(extProcImpl).directExecutor().build().start());

    CachedChannelManager channelManager = new CachedChannelManager(config -> {
      return grpcCleanup.register(
          InProcessChannelBuilder.forName(uniqueExtProcServerName).directExecutor().build());
    });

    ExternalProcessorFilter filter = new ExternalProcessorFilter(FAKE_CONTEXT, channelManager);
    ExternalProcessor proto = createBaseProto(uniqueExtProcServerName)
        .setProcessingMode(ProcessingMode.newBuilder()
            .setRequestBodyMode(ProcessingMode.BodySendMode.GRPC)
            .setResponseHeaderMode(ProcessingMode.HeaderSendMode.SKIP)
            .setResponseTrailerMode(ProcessingMode.HeaderSendMode.SKIP)
            .build())
        .build();
    ConfigOrError<ExternalProcessorFilterConfig> configOrError =
        provider.parseFilterConfig(Any.pack(proto), filterContext);
    ExternalProcessorFilterConfig filterConfig = configOrError.config;

    ClientInterceptor interceptor = filter.buildClientInterceptor(filterConfig, null, scheduler);

    MutableHandlerRegistry dataPlaneRegistry = new MutableHandlerRegistry();
    dataPlaneRegistry.addService(ServerServiceDefinition.builder("test.TestService")
        .addMethod(METHOD_BIDI_STREAMING, (call, headers) -> {
          call.sendHeaders(new Metadata());
          call.request(100);
          return new ServerCall.Listener<String>() {
            @Override
            public void onMessage(String message) {
              call.sendMessage("server-response-" + message);
            }

            @Override
            public void onHalfClose() {
              call.close(Status.OK, new Metadata());
            }
          };
        })
        .build());

    grpcCleanup.register(InProcessServerBuilder.forName(uniqueDataPlaneServerName)
        .fallbackHandlerRegistry(dataPlaneRegistry)
        .executor(Executors.newSingleThreadExecutor())
        .build().start());

    ManagedChannel channel =
        grpcCleanup.register(
            InProcessChannelBuilder.forName(uniqueDataPlaneServerName).directExecutor().build());
    Channel interceptedChannel = io.grpc.ClientInterceptors.interceptForward(
        channel,
        Arrays.asList(new XdsNameResolver.RawMessageClientInterceptor(), interceptor));

    ClientCall<String, String> call =
        interceptedChannel.newCall(
            METHOD_BIDI_STREAMING,
            DEFAULT_CALL_OPTIONS.withExecutor(MoreExecutors.directExecutor()));
    
    call.start(new ClientCall.Listener<String>() {
      @Override
      public void onHeaders(Metadata headers) {
        appEvents.add("HEADERS");
      }

      @Override
      public void onMessage(String message) {
        appEvents.add("MESSAGE:" + message);
      }

      @Override
      public void onClose(Status status, Metadata trailers) {
        appEvents.add("CLOSE:" + status.getCode());
        appTrailers.set(trailers);
        finishLatch.countDown();
      }
    }, new Metadata());

    call.request(100);
    
    // 1. Send Message 1 (should succeed and be allowed)
    call.sendMessage("msg1");
    
    // 2. Send Message 2 (should trigger the delay and then ImmediateResponse on ext_proc)
    call.sendMessage("msg2");
    
    // 3. Concurrent write of Message 3 (while ext_proc is sleeping)
    try {
      call.sendMessage("msg3");
    } catch (IllegalStateException e) {
      appEvents.add("WRITE_FAILED");
    }

    call.halfClose();

    assertThat(finishLatch.await(5, TimeUnit.SECONDS)).isTrue();
    assertThat(appEvents).contains("CLOSE:UNAUTHENTICATED");
    assertThat(appEvents).doesNotContain("WRITE_FAILED");
    assertThat(appTrailers.get().get(immediateKey)).isEqualTo("true");
    assertThat(extProcCompletedLatch.await(5, TimeUnit.SECONDS)).isTrue();
    
    sidecarResponseExecutor.shutdown();
    channelManager.close();
  }

  @Test
  @SuppressWarnings("unchecked")
  public void givenFailureModeAllowFalse_whenExtProcStreamFails_thenDataPlaneCallCancelled()
      throws Exception {
    ExternalProcessor proto = ExternalProcessor.newBuilder()
        .setGrpcService(GrpcService.newBuilder()
            .setGoogleGrpc(GrpcService.GoogleGrpc.newBuilder()
                .setTargetUri("in-process:///" + extProcServerName)
                .addChannelCredentialsPlugin(Any.newBuilder()
                    .setTypeUrl("type.googleapis.com/envoy.extensions.grpc_service." 
                + "channel_credentials.insecure.v3.InsecureCredentials")
                    .build())
                .build())
            .build())
        .setFailureModeAllow(false) // Fail Closed
        .build();
    ConfigOrError<ExternalProcessorFilterConfig> configOrError =
        provider.parseFilterConfig(Any.pack(proto), filterContext);
    assertThat(configOrError.errorDetail).isNull();
    ExternalProcessorFilterConfig filterConfig = configOrError.config;

    // External Processor Server triggers error
    ExternalProcessorGrpc.ExternalProcessorImplBase extProcImpl;
    extProcImpl = new ExternalProcessorGrpc.ExternalProcessorImplBase() {
      @Override
      @SuppressWarnings("unchecked")
      public StreamObserver<ProcessingRequest> process(
          final StreamObserver<ProcessingResponse> responseObserver) {
        ((ServerCallStreamObserver<ProcessingResponse>) responseObserver).request(100);
        return new StreamObserver<ProcessingRequest>() {
          @Override
          public void onNext(ProcessingRequest request) {
            if (request.hasRequestHeaders()) {
              // Fail the stream immediately on headers
              responseObserver.onError(
                  Status.INTERNAL
                      .withDescription("Simulated sidecar failure")
                      .asRuntimeException());
            }
          }

          @Override
          public void onError(Throwable t) {
          }

          @Override
          public void onCompleted() {
          }
        };
      }
    };
    grpcCleanup.register(InProcessServerBuilder.forName(extProcServerName)
        .addService(extProcImpl)
        .directExecutor()
        .build().start());

    CachedChannelManager channelManager = new CachedChannelManager(config -> {
      return grpcCleanup.register(
          InProcessChannelBuilder.forName(extProcServerName).directExecutor().build());
    });

    ExternalProcessorClientInterceptor interceptor = new ExternalProcessorClientInterceptor(
        filterConfig, channelManager, scheduler, FAKE_CONTEXT);

    ManagedChannel dataPlaneChannel = grpcCleanup.register(
        InProcessChannelBuilder.forName(dataPlaneServerName).directExecutor().build());

    final AtomicReference<Status> closedStatus = new AtomicReference<>();
    final CountDownLatch closedLatch = new CountDownLatch(1);
    ClientCall.Listener<String> appListener = new ClientCall.Listener<String>() {
      @Override
      public void onClose(Status status, Metadata trailers) {
        closedStatus.set(status);
        closedLatch.countDown();
      }
    };
    
    CallOptions callOptions = DEFAULT_CALL_OPTIONS.withExecutor(MoreExecutors.directExecutor());
    ClientCall<String, String> proxyCall =
        interceptCall(interceptor, METHOD_SAY_HELLO, callOptions, dataPlaneChannel);
    proxyCall.start(appListener, new Metadata());

    // Verify application receives INTERNAL due to sidecar failure
    assertThat(closedLatch.await(5, TimeUnit.SECONDS)).isTrue();
    assertThat(closedStatus.get().getCode()).isEqualTo(Status.Code.INTERNAL);
    assertThat(closedStatus.get().getDescription()).contains("External processor stream failed");
    
    proxyCall.cancel("Cleanup", null);
    channelManager.close();
  }

  @Test
  @SuppressWarnings("unchecked")
  public void givenFailureModeAllowTrue_whenExtProcStreamFails_thenCallFailsOpen()
      throws Exception {
    ExternalProcessor proto = ExternalProcessor.newBuilder()
        .setGrpcService(GrpcService.newBuilder()
            .setGoogleGrpc(GrpcService.GoogleGrpc.newBuilder()
                .setTargetUri("in-process:///" + extProcServerName)
                .addChannelCredentialsPlugin(Any.newBuilder()
                    .setTypeUrl("type.googleapis.com/envoy.extensions.grpc_service." 
                + "channel_credentials.insecure.v3.InsecureCredentials")
                    .build())
                .build())
            .build())
        .setFailureModeAllow(true) // Fail Open
        .build();
    ConfigOrError<ExternalProcessorFilterConfig> configOrError =
        provider.parseFilterConfig(Any.pack(proto), filterContext);
    assertThat(configOrError.errorDetail).isNull();
    ExternalProcessorFilterConfig filterConfig = configOrError.config;

    // External Processor Server
    ExternalProcessorGrpc.ExternalProcessorImplBase extProcImpl;
    extProcImpl = new ExternalProcessorGrpc.ExternalProcessorImplBase() {
      @Override
      @SuppressWarnings("unchecked")
      public StreamObserver<ProcessingRequest> process(
          final StreamObserver<ProcessingResponse> responseObserver) {
        ((ServerCallStreamObserver<ProcessingResponse>) responseObserver).request(100);
        return new StreamObserver<ProcessingRequest>() {
          @Override
          public void onNext(ProcessingRequest request) {
            if (request.hasRequestHeaders()) {
              new Thread(() -> {
                synchronized (responseObserver) {
                  responseObserver.onError(Status.INTERNAL.asRuntimeException());
                }
              }).start();
            }
          }

          @Override
          public void onError(Throwable t) {
          }

          @Override
          public void onCompleted() {
          }
        };
      }
    };
    grpcCleanup.register(InProcessServerBuilder.forName(extProcServerName)
        .addService(extProcImpl)
        .directExecutor()
        .build().start());

    CachedChannelManager channelManager = new CachedChannelManager(config -> {
      return grpcCleanup.register(
          InProcessChannelBuilder.forName(extProcServerName).directExecutor().build());
    });

    ExternalProcessorClientInterceptor interceptor = new ExternalProcessorClientInterceptor(
        filterConfig, channelManager, scheduler, FAKE_CONTEXT);

    final CountDownLatch dataPlaneLatch = new CountDownLatch(1);
    final CountDownLatch headersReceivedLatch = new CountDownLatch(1);
    final CountDownLatch resumeAsyncThreadLatch = new CountDownLatch(1);

    ServerInterceptor dataPlaneInterceptor = new ServerInterceptor() {
      @Override
      public <ReqT, RespT> ServerCall.Listener<ReqT> interceptCall(
          ServerCall<ReqT, RespT> call, Metadata headers, ServerCallHandler<ReqT, RespT> next) {
        headersReceivedLatch.countDown();
        try {
          resumeAsyncThreadLatch.await();
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
        }
        return next.startCall(call, headers);
      }
    };

    dataPlaneServiceRegistry.addService(ServerInterceptors.intercept(
        ServerServiceDefinition.builder("test.TestService")
            .addMethod(METHOD_SAY_HELLO, ServerCalls.asyncUnaryCall(
                (request, responseObserver) -> {
                  responseObserver.onNext("Hello " + request);
                  responseObserver.onCompleted();
                  dataPlaneLatch.countDown();
                }))
            .build(),
        dataPlaneInterceptor));

    ManagedChannel dataPlaneChannel = grpcCleanup.register(
        InProcessChannelBuilder.forName(dataPlaneServerName).directExecutor().build());

    final AtomicReference<Status> statusRef = new AtomicReference<>();
    final CountDownLatch closedLatch = new CountDownLatch(1);
    ClientCall.Listener<String> appListener = new ClientCall.Listener<String>() {
      @Override
      public void onClose(Status status, Metadata trailers) {
        statusRef.set(status);
        closedLatch.countDown();
      }
    };
    
    CallOptions callOptions = DEFAULT_CALL_OPTIONS.withExecutor(MoreExecutors.directExecutor());
    ClientCall<String, String> proxyCall =
        interceptCall(interceptor, METHOD_SAY_HELLO, callOptions, dataPlaneChannel);
    proxyCall.start(appListener, new Metadata());

    // Trigger unary call. request(1) starts it.
    proxyCall.request(1);

    // Wait for the async sidecar thread to enter activateCall() and block inside interceptCall
    assertThat(headersReceivedLatch.await(5, TimeUnit.SECONDS)).isTrue();

    // Now, while the async thread is blocked (and passThroughMode is still false),
    // send a message and half-close.
    proxyCall.sendMessage("test");
    proxyCall.halfClose();

    // Unblock the async thread
    resumeAsyncThreadLatch.countDown();

    // Verify data plane call reached (failed open)
    assertThat(dataPlaneLatch.await(5, TimeUnit.SECONDS)).isTrue();

    // Verify client call completes successfully
    assertThat(closedLatch.await(5, TimeUnit.SECONDS)).isTrue();
    assertThat(statusRef.get().isOk()).isTrue();
    
    channelManager.close();
  }

  @Test
  @SuppressWarnings("unchecked")
  public void givenObservabilityMode_whenDataPlaneClosed_thenSidecarCloseIsDeferred()
      throws Exception {
    ExternalProcessor proto = ExternalProcessor.newBuilder()
        .setGrpcService(GrpcService.newBuilder()
            .setGoogleGrpc(GrpcService.GoogleGrpc.newBuilder()
                .setTargetUri("in-process:///" + extProcServerName)
                .addChannelCredentialsPlugin(Any.newBuilder()
                    .setTypeUrl("type.googleapis.com/envoy.extensions.grpc_service." 
                + "channel_credentials.insecure.v3.InsecureCredentials")
                    .build())
                .build())
            .build())
        .setObservabilityMode(true)
        .setDeferredCloseTimeout(
            com.google.protobuf.Duration.newBuilder().setSeconds(10).build())
        .build();
    ConfigOrError<ExternalProcessorFilterConfig> configOrError =
        provider.parseFilterConfig(Any.pack(proto), filterContext);
    assertThat(configOrError.errorDetail).isNull();
    ExternalProcessorFilterConfig filterConfig = configOrError.config;

    // External Processor Server
    final CountDownLatch sidecarCompletedLatch = new CountDownLatch(1);
    ExternalProcessorGrpc.ExternalProcessorImplBase extProcImpl;
    extProcImpl = new ExternalProcessorGrpc.ExternalProcessorImplBase() {
      @Override
      @SuppressWarnings("unchecked")
      public StreamObserver<ProcessingRequest> process(
          final StreamObserver<ProcessingResponse> responseObserver) {
        ((ServerCallStreamObserver<ProcessingResponse>) responseObserver).request(100);
        return new StreamObserver<ProcessingRequest>() {
          @Override
          public void onNext(ProcessingRequest request) {
          }

          @Override
          public void onError(Throwable t) {
          }

          @Override
          public void onCompleted() {
            sidecarCompletedLatch.countDown();
          }
        };
      }
    };
    final io.grpc.Server extProcServer =
        grpcCleanup.register(
            InProcessServerBuilder.forName(extProcServerName)
                .addService(extProcImpl)
                .executor(fakeClock.getScheduledExecutorService())
                .build()
                .start());

    CachedChannelManager channelManager = new CachedChannelManager(config -> {
      return grpcCleanup.register(
          InProcessChannelBuilder.forName(extProcServerName)
              .executor(fakeClock.getScheduledExecutorService())
              .build());
    });

    ExternalProcessorClientInterceptor interceptor = new ExternalProcessorClientInterceptor(
        filterConfig, channelManager, scheduler, FAKE_CONTEXT);

    ManagedChannel dataPlaneChannel = grpcCleanup.register(
        InProcessChannelBuilder.forName(dataPlaneServerName)
            .executor(fakeClock.getScheduledExecutorService())
            .build());

    try {
      final AtomicInteger onCloseCallCount = new AtomicInteger(0);
      final CountDownLatch appCloseLatch = new CountDownLatch(1);
      ClientCall.Listener<String> appListener = new ClientCall.Listener<String>() {
        @Override public void onClose(Status status, Metadata trailers) {
          onCloseCallCount.incrementAndGet();
          appCloseLatch.countDown();
        }
      };
      
      CallOptions callOptions =
          DEFAULT_CALL_OPTIONS.withExecutor(fakeClock.getScheduledExecutorService());
      ClientCall<String, String> proxyCall =
          interceptCall(interceptor, METHOD_SAY_HELLO, callOptions, dataPlaneChannel);
      proxyCall.start(appListener, new Metadata());

      // Data plane closes immediately
      proxyCall.halfClose();
      dataPlaneServiceRegistry.addService(ServerServiceDefinition.builder("test.TestService")
          .addMethod(METHOD_SAY_HELLO, ServerCalls.asyncUnaryCall(
              (request, responseObserver) -> {
                responseObserver.onNext("test");
                responseObserver.onCompleted();
              }))
          .build());
      proxyCall.request(1);

      // Wait for app onClose
      for (int i = 0; i < 1000 && appCloseLatch.getCount() > 0; i++) {
        fakeClock.forwardTime(1, TimeUnit.SECONDS);
      }
      assertThat(appCloseLatch.await(5, TimeUnit.SECONDS)).isTrue();
      assertThat(onCloseCallCount.get()).isEqualTo(1);

      // At this point, app received onClose, but sidecar should NOT be completed yet
      assertThat(sidecarCompletedLatch.getCount()).isEqualTo(1);

      // Fast forward time to trigger deferred close
      fakeClock.forwardTime(10, TimeUnit.SECONDS);
      
      for (int i = 0; i < 100 && sidecarCompletedLatch.getCount() > 0; i++) {
        fakeClock.forwardTime(1, TimeUnit.SECONDS);
      }
      assertThat(sidecarCompletedLatch.await(5, TimeUnit.SECONDS)).isTrue();
      
      proxyCall.cancel("Cleanup", null);
    } finally {
      dataPlaneChannel.shutdownNow();
      extProcServer.shutdownNow();
      for (int i = 0;
          i < 100 && (!dataPlaneChannel.isTerminated() || !extProcServer.isTerminated());
          i++) {
        fakeClock.forwardTime(1, TimeUnit.SECONDS);
      }
      channelManager.close();
    }
  }

  @Test
  @SuppressWarnings("unchecked")
  public void givenUnsupportedCompressionInResponse_whenReceived_thenStreamErrored()
      throws Exception {
    String uniqueExtProcServerName =
        "extProc-compression-" + InProcessServerBuilder.generateName();
    String uniqueDataPlaneServerName =
        "dataPlane-compression-" + InProcessServerBuilder.generateName();
    ExternalProcessor proto = ExternalProcessor.newBuilder()
        .setGrpcService(GrpcService.newBuilder()
            .setGoogleGrpc(GrpcService.GoogleGrpc.newBuilder()
                .setTargetUri("in-process:///" + uniqueExtProcServerName)
                .addChannelCredentialsPlugin(Any.newBuilder()
                    .setTypeUrl("type.googleapis.com/envoy.extensions.grpc_service." 
                + "channel_credentials.insecure.v3.InsecureCredentials")
                    .build())
                .build())
            .build())
        .setProcessingMode(ProcessingMode.newBuilder()
            .setRequestBodyMode(ProcessingMode.BodySendMode.GRPC).build())
        .build();
    ConfigOrError<ExternalProcessorFilterConfig> configOrError =
        provider.parseFilterConfig(Any.pack(proto), filterContext);
    assertThat(configOrError.errorDetail).isNull();
    ExternalProcessorFilterConfig filterConfig = configOrError.config;

    // External Processor Server
    ExternalProcessorGrpc.ExternalProcessorImplBase extProcImpl;
    extProcImpl = new ExternalProcessorGrpc.ExternalProcessorImplBase() {
      @Override
      @SuppressWarnings("unchecked")
      public StreamObserver<ProcessingRequest> process(
          final StreamObserver<ProcessingResponse> responseObserver) {
        ((ServerCallStreamObserver<ProcessingResponse>) responseObserver).request(100);
        return new StreamObserver<ProcessingRequest>() {
          @Override
          public void onNext(ProcessingRequest request) {
            if (request.hasRequestHeaders()) {
              synchronized (responseObserver) {
                responseObserver.onNext(ProcessingResponse.newBuilder()
                    .setRequestHeaders(HeadersResponse.newBuilder()
                        .setResponse(CommonResponse.newBuilder().build())
                        .build())
                    .build());
              }
            } else if (request.hasRequestBody()) {
              // Simulate sidecar sending compressed body mutation (unsupported)
              synchronized (responseObserver) {
                responseObserver.onNext(ProcessingResponse.newBuilder()
                    .setRequestBody(BodyResponse.newBuilder()
                        .setResponse(CommonResponse.newBuilder()
                            .setBodyMutation(BodyMutation.newBuilder()
                                .setStreamedResponse(StreamedBodyResponse.newBuilder()
                                    .setGrpcMessageCompressed(true)
                                    .build())
                                .build())
                            .build())
                        .build())
                    .build());
              }
            }
          }

          @Override
          public void onError(Throwable t) {
          }

          @Override
          public void onCompleted() {
            new Thread(() -> {
              synchronized (responseObserver) {
                responseObserver.onCompleted();
              }
            }).start();
          }
        };
      }
    };
    grpcCleanup.register(InProcessServerBuilder.forName(uniqueExtProcServerName)
        .addService(extProcImpl)
        .executor(fakeClock.getScheduledExecutorService())
        .build().start());

    CachedChannelManager channelManager = new CachedChannelManager(config -> {
      return grpcCleanup.register(
          InProcessChannelBuilder.forName(uniqueExtProcServerName)
              .executor(fakeClock.getScheduledExecutorService())
              .build());
    });

    ExternalProcessorClientInterceptor interceptor = new ExternalProcessorClientInterceptor(
        filterConfig, channelManager, scheduler, FAKE_CONTEXT);

    final CountDownLatch dataPlaneLatch = new CountDownLatch(1);
    MutableHandlerRegistry uniqueRegistry = new MutableHandlerRegistry();
    grpcCleanup.register(InProcessServerBuilder.forName(uniqueDataPlaneServerName)
        .fallbackHandlerRegistry(uniqueRegistry)
        .directExecutor()
        .build().start());
    uniqueRegistry.addService(ServerInterceptors.intercept(
        ServerServiceDefinition.builder("test.TestService")
            .addMethod(METHOD_SAY_HELLO, ServerCalls.asyncUnaryCall(
                (request, responseObserver) -> {
                  responseObserver.onNext("Hello " + request);
                  responseObserver.onCompleted();
                  dataPlaneLatch.countDown();
                }))
            .build(),
        new ServerInterceptor() {
          @Override
          public <ReqT, RespT> ServerCall.Listener<ReqT> interceptCall(
              ServerCall<ReqT, RespT> call, Metadata headers, ServerCallHandler<ReqT, RespT> next) {
            return next.startCall(call, headers);
          }
        }));

    ManagedChannel dataPlaneChannel = grpcCleanup.register(
        InProcessChannelBuilder.forName(uniqueDataPlaneServerName)
            .executor(fakeClock.getScheduledExecutorService())
            .build());

    final AtomicReference<Status> closedStatus = new AtomicReference<>();
    final CountDownLatch closedLatch = new CountDownLatch(1);
    ClientCall.Listener<String> appListener = new ClientCall.Listener<String>() {
      @Override
      public void onClose(Status status, Metadata trailers) {
        closedStatus.set(status);
        closedLatch.countDown();
      }
    };
    
    CallOptions callOptions =
        DEFAULT_CALL_OPTIONS.withExecutor(fakeClock.getScheduledExecutorService());
    ClientCall<String, String> proxyCall =
        interceptCall(interceptor, METHOD_SAY_HELLO, callOptions, dataPlaneChannel);
    proxyCall.start(appListener, new Metadata());

    // Wait for sidecar to receive headers and filter to activate call
    for (int i = 0; i < 5000 && closedLatch.getCount() > 0; i++) {
      fakeClock.forwardTime(10, TimeUnit.MILLISECONDS);
      Thread.sleep(1);
    }

    // Trigger request body processing to hit the unsupported compression check
    proxyCall.request(1);
    proxyCall.sendMessage("test");
    proxyCall.halfClose();

    // Verify application receives INTERNAL with correct description
    for (int i = 0; i < 10000 && closedLatch.getCount() > 0; i++) {
      fakeClock.forwardTime(1, TimeUnit.MILLISECONDS);
    }
    assertThat(closedLatch.await(5, TimeUnit.SECONDS)).isTrue();
    assertThat(closedStatus.get().getCode()).isEqualTo(Status.Code.INTERNAL);
    assertThat(closedStatus.get().getDescription())
        .contains("gRPC message compression not supported in ext_proc");
    
    proxyCall.cancel("Cleanup", null);
    channelManager.close();
  }

  @Test
  @SuppressWarnings("unchecked")
  public void givenUnsupportedCompressionInResponseBody_whenReceived_thenStreamErrored()
      throws Exception {
    String uniqueExtProcServerName =
        "extProc-resp-compression-" + InProcessServerBuilder.generateName();
    String uniqueDataPlaneServerName =
        "dataPlane-resp-compression-" + InProcessServerBuilder.generateName();
    ExternalProcessor proto = ExternalProcessor.newBuilder()
        .setGrpcService(GrpcService.newBuilder()
            .setGoogleGrpc(GrpcService.GoogleGrpc.newBuilder()
                .setTargetUri("in-process:///" + uniqueExtProcServerName)
                .addChannelCredentialsPlugin(Any.newBuilder()
                    .setTypeUrl("type.googleapis.com/envoy.extensions.grpc_service." 
                + "channel_credentials.insecure.v3.InsecureCredentials")
                    .build())
                .build())
            .build())
        .setProcessingMode(ProcessingMode.newBuilder()
            .setResponseHeaderMode(ProcessingMode.HeaderSendMode.SEND)
            .setResponseBodyMode(ProcessingMode.BodySendMode.GRPC)
            .setResponseTrailerMode(ProcessingMode.HeaderSendMode.SEND)
            .build())
        .build();
    ConfigOrError<ExternalProcessorFilterConfig> configOrError =
        provider.parseFilterConfig(Any.pack(proto), filterContext);
    assertThat(configOrError.errorDetail).isNull();
    ExternalProcessorFilterConfig filterConfig = configOrError.config;

    // External Processor Server
    ExternalProcessorGrpc.ExternalProcessorImplBase extProcImpl;
    extProcImpl = new ExternalProcessorGrpc.ExternalProcessorImplBase() {
      @Override
      @SuppressWarnings("unchecked")
      public StreamObserver<ProcessingRequest> process(
          final StreamObserver<ProcessingResponse> responseObserver) {
        ((ServerCallStreamObserver<ProcessingResponse>) responseObserver).request(100);
        return new StreamObserver<ProcessingRequest>() {
          @Override
          public void onNext(ProcessingRequest request) {
            if (request.hasRequestHeaders()) {
              responseObserver.onNext(ProcessingResponse.newBuilder()
                  .setRequestHeaders(HeadersResponse.newBuilder()
                      .setResponse(CommonResponse.newBuilder().build())
                      .build())
                  .build());
            } else if (request.hasRequestBody()) {
              responseObserver.onNext(ProcessingResponse.newBuilder()
                  .setRequestBody(BodyResponse.newBuilder()
                      .setResponse(CommonResponse.newBuilder().build())
                      .build())
                  .build());
            } else if (request.hasResponseHeaders()) {
              responseObserver.onNext(ProcessingResponse.newBuilder()
                  .setResponseHeaders(HeadersResponse.newBuilder()
                      .setResponse(CommonResponse.newBuilder().build())
                      .build())
                  .build());
            } else if (request.hasResponseBody()) {
              // Simulate sidecar sending compressed body mutation (unsupported) for response body
              responseObserver.onNext(ProcessingResponse.newBuilder()
                  .setResponseBody(BodyResponse.newBuilder()
                      .setResponse(CommonResponse.newBuilder()
                          .setBodyMutation(BodyMutation.newBuilder()
                              .setStreamedResponse(StreamedBodyResponse.newBuilder()
                                  .setGrpcMessageCompressed(true)
                                  .build())
                              .build())
                          .build())
                      .build())
                  .build());
            }
          }

          @Override
          public void onError(Throwable t) {
          }

          @Override
          public void onCompleted() {
            responseObserver.onCompleted();
          }
        };
      }
    };
    grpcCleanup.register(InProcessServerBuilder.forName(uniqueExtProcServerName)
        .addService(extProcImpl)
        .directExecutor()
        .build().start());

    CachedChannelManager channelManager = new CachedChannelManager(config -> {
      return grpcCleanup.register(
          InProcessChannelBuilder.forName(uniqueExtProcServerName).directExecutor().build());
    });

    ExternalProcessorClientInterceptor interceptor = new ExternalProcessorClientInterceptor(
        filterConfig, channelManager, scheduler, FAKE_CONTEXT);

    MutableHandlerRegistry uniqueRegistry = new MutableHandlerRegistry();
    grpcCleanup.register(InProcessServerBuilder.forName(uniqueDataPlaneServerName)
        .fallbackHandlerRegistry(uniqueRegistry)
        .directExecutor()
        .build().start());
    uniqueRegistry.addService(ServerServiceDefinition.builder("test.TestService")
        .addMethod(METHOD_SAY_HELLO, ServerCalls.asyncUnaryCall(
            (request, responseObserver) -> {
              responseObserver.onNext("Hello");
              responseObserver.onCompleted();
            }))
        .build());

    ManagedChannel dataPlaneChannel =
        grpcCleanup.register(
            InProcessChannelBuilder.forName(uniqueDataPlaneServerName).directExecutor().build());

    final AtomicReference<Status> closedStatus = new AtomicReference<>();
    final CountDownLatch closedLatch = new CountDownLatch(1);
    ClientCall.Listener<String> appListener = new ClientCall.Listener<String>() {
      @Override public void onClose(Status status, Metadata trailers) {
        closedStatus.set(status);
        closedLatch.countDown();
      }
    };
    
    CallOptions callOptions = DEFAULT_CALL_OPTIONS.withExecutor(MoreExecutors.directExecutor());
    ClientCall<String, String> proxyCall =
        interceptCall(interceptor, METHOD_SAY_HELLO, callOptions, dataPlaneChannel);
    proxyCall.start(appListener, new Metadata());

    proxyCall.request(1);
    proxyCall.sendMessage("test");
    proxyCall.halfClose();

    // Verify application receives INTERNAL with correct description
    assertThat(closedLatch.await(5, TimeUnit.SECONDS)).isTrue();
    assertThat(closedStatus.get().getCode()).isEqualTo(Status.Code.INTERNAL);
    assertThat(closedStatus.get().getDescription())
        .contains("gRPC message compression not supported in ext_proc");
    
    proxyCall.cancel("Cleanup", null);
    channelManager.close();
  }

  @Test
  @SuppressWarnings("unchecked")
  public void givenHeaderSendModeDefault_whenProcessing_thenFollowsDefaultBehavior()
      throws Exception {
    String uniqueExtProcServerName = InProcessServerBuilder.generateName();
    String uniqueDataPlaneServerName = InProcessServerBuilder.generateName();
    ExternalProcessor proto = ExternalProcessor.newBuilder()
        .setGrpcService(GrpcService.newBuilder()
            .setGoogleGrpc(GrpcService.GoogleGrpc.newBuilder()
                .setTargetUri("in-process:///" + uniqueExtProcServerName)
                .addChannelCredentialsPlugin(Any.newBuilder()
                    .setTypeUrl("type.googleapis.com/envoy.extensions.grpc_service." 
                + "channel_credentials.insecure.v3.InsecureCredentials")
                    .build())
                .build())
            .build())
        .setProcessingMode(ProcessingMode.newBuilder()
            .setRequestHeaderMode(ProcessingMode.HeaderSendMode.DEFAULT)
            .setResponseHeaderMode(ProcessingMode.HeaderSendMode.DEFAULT)
            .setResponseTrailerMode(ProcessingMode.HeaderSendMode.DEFAULT).build())
        .build();
    ConfigOrError<ExternalProcessorFilterConfig> configOrError =
        provider.parseFilterConfig(Any.pack(proto), filterContext);
    assertThat(configOrError.errorDetail).isNull();
    ExternalProcessorFilterConfig filterConfig = configOrError.config;

    // External Processor Server
    final AtomicInteger sidecarRequestHeaderCount = new AtomicInteger(0);
    final AtomicInteger sidecarResponseHeaderCount = new AtomicInteger(0);
    final AtomicInteger sidecarResponseTrailerCount = new AtomicInteger(0);
    ExternalProcessorGrpc.ExternalProcessorImplBase extProcImpl;
    extProcImpl = new ExternalProcessorGrpc.ExternalProcessorImplBase() {
      @Override
      @SuppressWarnings("unchecked")
      public StreamObserver<ProcessingRequest> process(
          final StreamObserver<ProcessingResponse> responseObserver) {
        ((ServerCallStreamObserver<ProcessingResponse>) responseObserver).request(100);
        return new StreamObserver<ProcessingRequest>() {
          @Override
          public void onNext(ProcessingRequest request) {
            if (request.hasRequestHeaders()) {
              sidecarRequestHeaderCount.incrementAndGet();
              responseObserver.onNext(ProcessingResponse.newBuilder()
                  .setRequestHeaders(HeadersResponse.newBuilder().build())
                  .build());
            } else if (request.hasResponseHeaders()) {
              sidecarResponseHeaderCount.incrementAndGet();
              responseObserver.onNext(ProcessingResponse.newBuilder()
                  .setResponseHeaders(HeadersResponse.newBuilder().build())
                  .build());
            } else if (request.hasResponseTrailers()) {
              sidecarResponseTrailerCount.incrementAndGet();
              responseObserver.onNext(ProcessingResponse.newBuilder()
                  .setResponseTrailers(TrailersResponse.newBuilder().build())
                  .build());
              responseObserver.onCompleted();
            }
          }

          @Override
          public void onError(Throwable t) {
          }

          @Override
          public void onCompleted() {
          }
        };
      }
    };
    final io.grpc.Server extProcServer =
        grpcCleanup.register(
            InProcessServerBuilder.forName(uniqueExtProcServerName)
                .addService(extProcImpl)
                .executor(fakeClock.getScheduledExecutorService())
                .build()
                .start());

    CachedChannelManager channelManager = new CachedChannelManager(config -> {
      return grpcCleanup.register(
          InProcessChannelBuilder.forName(uniqueExtProcServerName)
              .executor(fakeClock.getScheduledExecutorService())
              .build());
    });

    ExternalProcessorClientInterceptor interceptor = new ExternalProcessorClientInterceptor(
        filterConfig, channelManager, scheduler, FAKE_CONTEXT);

    MutableHandlerRegistry uniqueRegistry = new MutableHandlerRegistry();
    final io.grpc.Server dataPlaneServer =
        grpcCleanup.register(
            InProcessServerBuilder.forName(uniqueDataPlaneServerName)
                .fallbackHandlerRegistry(uniqueRegistry)
                .executor(fakeClock.getScheduledExecutorService())
                .build()
                .start());
    uniqueRegistry.addService(ServerServiceDefinition.builder("test.TestService")
        .addMethod(METHOD_SAY_HELLO, ServerCalls.asyncUnaryCall(
            (request, responseObserver) -> {
              responseObserver.onNext("test");
              responseObserver.onCompleted();
            }))
        .build());

    ManagedChannel dataPlaneChannel = grpcCleanup.register(
        InProcessChannelBuilder.forName(uniqueDataPlaneServerName)
            .executor(fakeClock.getScheduledExecutorService())
            .build());

    try {
      final CountDownLatch finishLatch = new CountDownLatch(1);
      CallOptions callOptions =
          DEFAULT_CALL_OPTIONS.withExecutor(fakeClock.getScheduledExecutorService());
      ClientCall<String, String> proxyCall =
          interceptCall(interceptor, METHOD_SAY_HELLO, callOptions, dataPlaneChannel);
      proxyCall.start(new ClientCall.Listener<String>() {
        @Override public void onClose(Status status, Metadata trailers) {
          finishLatch.countDown();
        }
      }, new Metadata());
      proxyCall.request(1);
      proxyCall.sendMessage("test");
      proxyCall.halfClose();

      for (int i = 0; i < 1000 && finishLatch.getCount() > 0; i++) {
        fakeClock.forwardTime(1, TimeUnit.SECONDS);
        Thread.sleep(1);
      }
      assertThat(finishLatch.await(5, TimeUnit.SECONDS)).isTrue();
      
      // Defaults: Request headers SENT, Response headers SENT, Response trailers SKIPPED
      assertThat(sidecarRequestHeaderCount.get()).isEqualTo(1);
      assertThat(sidecarResponseHeaderCount.get()).isEqualTo(1);
      assertThat(sidecarResponseTrailerCount.get()).isEqualTo(0);

      proxyCall.cancel("Cleanup", null);
    } finally {
      dataPlaneChannel.shutdownNow();
      dataPlaneServer.shutdownNow();
      extProcServer.shutdownNow();
      for (int i = 0;
          i < 100
              && (!dataPlaneChannel.isTerminated()
                  || !dataPlaneServer.isTerminated()
                  || !extProcServer.isTerminated());
          i++) {
        fakeClock.forwardTime(1, TimeUnit.SECONDS);
        Thread.sleep(1);
      }
      channelManager.close();
    }
  }

  // --- Category 17: Immediate Response Handling ---

  @Test
  @SuppressWarnings("unchecked")
  public void givenImmediateResponse_whenReceived_thenDataPlaneCallCancelled()
      throws Exception {
    ExternalProcessor proto = ExternalProcessor.newBuilder()
        .setGrpcService(GrpcService.newBuilder()
            .setGoogleGrpc(GrpcService.GoogleGrpc.newBuilder()
                .setTargetUri("in-process:///" + extProcServerName)
                .addChannelCredentialsPlugin(Any.newBuilder()
                    .setTypeUrl("type.googleapis.com/envoy.extensions.grpc_service." 
                + "channel_credentials.insecure.v3.InsecureCredentials")
                    .build())
                .build())
            .build())
        .build();
    ConfigOrError<ExternalProcessorFilterConfig> configOrError =
        provider.parseFilterConfig(Any.pack(proto), filterContext);
    assertThat(configOrError.errorDetail).isNull();
    ExternalProcessorFilterConfig filterConfig = configOrError.config;

    // External Processor Server
    ExternalProcessorGrpc.ExternalProcessorImplBase extProcImpl;
    extProcImpl = new ExternalProcessorGrpc.ExternalProcessorImplBase() {
      @Override
      @SuppressWarnings("unchecked")
      public StreamObserver<ProcessingRequest> process(
          final StreamObserver<ProcessingResponse> responseObserver) {
        ((ServerCallStreamObserver<ProcessingResponse>) responseObserver).request(100);
        return new StreamObserver<ProcessingRequest>() {
          @Override
          public void onNext(ProcessingRequest request) {
            if (request.hasRequestHeaders()) {
              responseObserver.onNext(ProcessingResponse.newBuilder()
                  .setImmediateResponse(ImmediateResponse.newBuilder()
                      .setGrpcStatus(
                          io.envoyproxy.envoy.service.ext_proc.v3.GrpcStatus.newBuilder()
                              .setStatus(Status.UNAUTHENTICATED.getCode().value())
                              .build())
                      .setDetails("Custom security rejection")
                      .build())
                  .build());
              responseObserver.onCompleted();
            }
          }

          @Override
          public void onError(Throwable t) {
          }

          @Override
          public void onCompleted() {
          }
        };
      }
    };
    grpcCleanup.register(InProcessServerBuilder.forName(extProcServerName)
        .addService(extProcImpl)
        .directExecutor()
        .build().start());

    CachedChannelManager channelManager = new CachedChannelManager(config -> {
      return grpcCleanup.register(
          InProcessChannelBuilder.forName(extProcServerName)
              .directExecutor()
              .build());
    });

    ExternalProcessorClientInterceptor interceptor = new ExternalProcessorClientInterceptor(
        filterConfig, channelManager, scheduler, FAKE_CONTEXT);

    final AtomicBoolean dataPlaneStarted = new AtomicBoolean(false);
    dataPlaneServiceRegistry.addService(ServerServiceDefinition.builder("test.TestService")
        .addMethod(METHOD_SAY_HELLO, ServerCalls.asyncUnaryCall(
            (request, responseObserver) -> {
              dataPlaneStarted.set(true);
              responseObserver.onNext("Hello " + request);
              responseObserver.onCompleted();
            }))
        .build());

    ManagedChannel dataPlaneChannel = grpcCleanup.register(
        InProcessChannelBuilder.forName(dataPlaneServerName).directExecutor().build());

    final AtomicReference<Status> closedStatus = new AtomicReference<>();
    final CountDownLatch closedLatch = new CountDownLatch(1);
    ClientCall.Listener<String> appListener = new ClientCall.Listener<String>() {
      @Override
      public void onClose(Status status, Metadata trailers) {
        closedStatus.set(status);
        closedLatch.countDown();
      }
    };
    
    CallOptions callOptions = DEFAULT_CALL_OPTIONS.withExecutor(MoreExecutors.directExecutor());
    ClientCall<String, String> proxyCall =
        interceptCall(interceptor, METHOD_SAY_HELLO, callOptions, dataPlaneChannel);
    proxyCall.start(appListener, new Metadata());

    // Verify app listener notified with the correct status and details
    assertThat(closedLatch.await(5, TimeUnit.SECONDS)).isTrue();
    assertThat(closedStatus.get().getCode()).isEqualTo(Status.Code.UNAUTHENTICATED);
    assertThat(closedStatus.get().getDescription()).isEqualTo("Custom security rejection");
    
    // Data plane call should NOT have been started as sidecar rejected immediately on headers
    assertThat(dataPlaneStarted.get()).isFalse();
    
    proxyCall.cancel("Cleanup", null);
    channelManager.close();
  }

  @Test
  @SuppressWarnings("unchecked")
  public void givenImmediateResponseAndObservabilityTrue_whenReceived_thenImmediateResponseIgnored()
      throws Exception {
    ExternalProcessor proto = ExternalProcessor.newBuilder()
        .setGrpcService(GrpcService.newBuilder()
            .setGoogleGrpc(GrpcService.GoogleGrpc.newBuilder()
                .setTargetUri("in-process:///" + extProcServerName)
                .addChannelCredentialsPlugin(Any.newBuilder()
                    .setTypeUrl("type.googleapis.com/envoy.extensions.grpc_service." 
                + "channel_credentials.insecure.v3.InsecureCredentials")
                    .build())
                .build())
            .build())
        .setObservabilityMode(true)
        .build();
    ConfigOrError<ExternalProcessorFilterConfig> configOrError =
        provider.parseFilterConfig(Any.pack(proto), filterContext);
    assertThat(configOrError.errorDetail).isNull();
    ExternalProcessorFilterConfig filterConfig = configOrError.config;

    // External Processor Server sends ImmediateResponse
    ExternalProcessorGrpc.ExternalProcessorImplBase extProcImpl;
    extProcImpl = new ExternalProcessorGrpc.ExternalProcessorImplBase() {
      @Override
      @SuppressWarnings("unchecked")
      public StreamObserver<ProcessingRequest> process(
          final StreamObserver<ProcessingResponse> responseObserver) {
        ((ServerCallStreamObserver<ProcessingResponse>) responseObserver).request(100);
        return new StreamObserver<ProcessingRequest>() {
          @Override
          public void onNext(ProcessingRequest request) {
            if (request.hasRequestHeaders()) {
              responseObserver.onNext(ProcessingResponse.newBuilder()
                  .setImmediateResponse(ImmediateResponse.newBuilder()
                      .setGrpcStatus(
                          io.envoyproxy.envoy.service.ext_proc.v3.GrpcStatus.newBuilder()
                              .setStatus(Status.UNAUTHENTICATED.getCode().value())
                              .build())
                      .setDetails("Custom security rejection")
                      .build())
                  .build());
              responseObserver.onCompleted();
            }
          }

          @Override
          public void onError(Throwable t) {}

          @Override
          public void onCompleted() {}
        };
      }
    };
    grpcCleanup.register(InProcessServerBuilder.forName(extProcServerName)
        .addService(extProcImpl)
        .directExecutor()
        .build().start());

    CachedChannelManager channelManager = new CachedChannelManager(config -> {
      return grpcCleanup.register(
          InProcessChannelBuilder.forName(extProcServerName)
              .directExecutor()
              .build());
    });

    ExternalProcessorClientInterceptor interceptor = new ExternalProcessorClientInterceptor(
        filterConfig, channelManager, scheduler, FAKE_CONTEXT);

    final CountDownLatch dataPlaneLatch = new CountDownLatch(1);
    dataPlaneServiceRegistry.addService(ServerServiceDefinition.builder("test.TestService")
        .addMethod(METHOD_SAY_HELLO, ServerCalls.asyncUnaryCall(
            (request, responseObserver) -> {
              responseObserver.onNext("Hello " + request);
              responseObserver.onCompleted();
              dataPlaneLatch.countDown();
            }))
        .build());

    ManagedChannel dataPlaneChannel = grpcCleanup.register(
        InProcessChannelBuilder.forName(dataPlaneServerName).directExecutor().build());

    final CountDownLatch closedLatch = new CountDownLatch(1);
    final AtomicReference<Status> closedStatus = new AtomicReference<>();
    ClientCall.Listener<String> appListener = new ClientCall.Listener<String>() {
      @Override
      public void onClose(Status status, Metadata trailers) {
        closedStatus.set(status);
        closedLatch.countDown();
      }
    };
    
    CallOptions callOptions = DEFAULT_CALL_OPTIONS.withExecutor(MoreExecutors.directExecutor());
    ClientCall<String, String> proxyCall =
        interceptCall(interceptor, METHOD_SAY_HELLO, callOptions, dataPlaneChannel);
    proxyCall.start(appListener, new Metadata());

    proxyCall.request(1);
    proxyCall.sendMessage("test");
    proxyCall.halfClose();

    // In observability mode, the call should NOT be cancelled by the immediate response.
    // It should proceed normally to the data plane and finish successfully (Status.OK).
    assertThat(dataPlaneLatch.await(5, TimeUnit.SECONDS)).isTrue();
    assertThat(closedLatch.await(5, TimeUnit.SECONDS)).isTrue();
    assertThat(closedStatus.get().isOk()).isTrue();
    
    proxyCall.cancel("Cleanup", null);
    channelManager.close();
  }

  @Test
  @SuppressWarnings("unchecked")
  public void givenImmediateResponseDisabled_whenReceivedBeforeActivation_thenSidecarStreamErrored()
      throws Exception {
    ExternalProcessor proto = ExternalProcessor.newBuilder()
        .setGrpcService(GrpcService.newBuilder()
            .setGoogleGrpc(GrpcService.GoogleGrpc.newBuilder()
                .setTargetUri("in-process:///" + extProcServerName)
                .addChannelCredentialsPlugin(Any.newBuilder()
                    .setTypeUrl("type.googleapis.com/envoy.extensions.grpc_service." 
                + "channel_credentials.insecure.v3.InsecureCredentials")
                    .build())
                .build())
            .build())
        .setDisableImmediateResponse(true)
        .build();
    ConfigOrError<ExternalProcessorFilterConfig> configOrError =
        provider.parseFilterConfig(Any.pack(proto), filterContext);
    assertThat(configOrError.errorDetail).isNull();
    ExternalProcessorFilterConfig filterConfig = configOrError.config;

    // External Processor Server sends immediate response despite being disabled
    final io.grpc.Server extProcServer =
        grpcCleanup.register(
            InProcessServerBuilder.forName(extProcServerName)
        .addService(new ExternalProcessorGrpc.ExternalProcessorImplBase() {
          @Override
          public StreamObserver<ProcessingRequest> process(
              final StreamObserver<ProcessingResponse> responseObserver) {
            ((ServerCallStreamObserver<ProcessingResponse>) responseObserver).request(100);
            return new StreamObserver<ProcessingRequest>() {
              @Override
              public void onNext(ProcessingRequest request) {
                if (request.hasRequestHeaders()) {
                  responseObserver.onNext(ProcessingResponse.newBuilder()
                      .setImmediateResponse(
                          ImmediateResponse.newBuilder()
                              .setGrpcStatus(
                                  io.envoyproxy.envoy.service.ext_proc.v3.GrpcStatus.newBuilder()
                                      .setStatus(Status.UNAUTHENTICATED.getCode().value())
                                      .build())
                              .build())
                      .build());
                }
              }

              @Override
              public void onError(Throwable t) {
              }

              @Override
              public void onCompleted() {
              }
            };
          }
        })
        .executor(fakeClock.getScheduledExecutorService())
        .build().start());

    CachedChannelManager channelManager = new CachedChannelManager(config -> {
      return grpcCleanup.register(
          InProcessChannelBuilder.forName(extProcServerName)
              .executor(fakeClock.getScheduledExecutorService())
              .build());
    });

    ExternalProcessorClientInterceptor interceptor = new ExternalProcessorClientInterceptor(
        filterConfig, channelManager, scheduler, FAKE_CONTEXT);

    ManagedChannel dataPlaneChannel = grpcCleanup.register(
        InProcessChannelBuilder.forName(dataPlaneServerName)
            .executor(fakeClock.getScheduledExecutorService())
            .build());

    try {
      final AtomicReference<Status> closedStatus = new AtomicReference<>();
      final CountDownLatch closedLatch = new CountDownLatch(1);
      ClientCall.Listener<String> appListener = new ClientCall.Listener<String>() {
        @Override public void onClose(Status status, Metadata trailers) {
          closedStatus.set(status);
          closedLatch.countDown();
        }
      };
      
      CallOptions callOptions =
          DEFAULT_CALL_OPTIONS.withExecutor(fakeClock.getScheduledExecutorService());
      ClientCall<String, String> proxyCall =
          interceptCall(interceptor, METHOD_SAY_HELLO, callOptions, dataPlaneChannel);
      proxyCall.start(appListener, new Metadata());

      for (int i = 0; i < 1000 && closedLatch.getCount() > 0; i++) {
        fakeClock.forwardTime(1, TimeUnit.SECONDS);
        Thread.sleep(1);
      }
      // Verify app listener notified with an error (not the sidecar's UNAUTHENTICATED)
      assertThat(closedLatch.await(5, TimeUnit.SECONDS)).isTrue();
      assertThat(closedStatus.get().getCode()).isEqualTo(Status.Code.INTERNAL);
      
      proxyCall.cancel("Cleanup", null);
    } finally {
      dataPlaneChannel.shutdownNow();
      extProcServer.shutdownNow();
      for (int i = 0;
          i < 100 && (!dataPlaneChannel.isTerminated() || !extProcServer.isTerminated());
          i++) {
        fakeClock.forwardTime(1, TimeUnit.SECONDS);
        Thread.sleep(1);
      }
      channelManager.close();
    }
  }

  @Test
  @SuppressWarnings("unchecked")
  public void givenImmediateResponseDisabled_whenReceivedAfterActivation_thenSidecarStreamErrored()
      throws Exception {
    ExternalProcessor proto = ExternalProcessor.newBuilder()
        .setGrpcService(GrpcService.newBuilder()
            .setGoogleGrpc(GrpcService.GoogleGrpc.newBuilder()
                .setTargetUri("in-process:///" + extProcServerName)
                .addChannelCredentialsPlugin(Any.newBuilder()
                    .setTypeUrl("type.googleapis.com/envoy.extensions.grpc_service." 
                + "channel_credentials.insecure.v3.InsecureCredentials")
                    .build())
                .build())
            .build())
        .setDisableImmediateResponse(true)
        .build();
    ConfigOrError<ExternalProcessorFilterConfig> configOrError =
        provider.parseFilterConfig(Any.pack(proto), filterContext);
    assertThat(configOrError.errorDetail).isNull();
    ExternalProcessorFilterConfig filterConfig = configOrError.config;

    // External Processor Server sends request headers first (activating the call)
    // and then schedules an immediate response (which is disabled)
    final io.grpc.Server extProcServer =
        grpcCleanup.register(
            InProcessServerBuilder.forName(extProcServerName)
        .addService(new ExternalProcessorGrpc.ExternalProcessorImplBase() {
          @Override
          public StreamObserver<ProcessingRequest> process(
              final StreamObserver<ProcessingResponse> responseObserver) {
            ((ServerCallStreamObserver<ProcessingResponse>) responseObserver).request(100);
            return new StreamObserver<ProcessingRequest>() {
              @Override
              public void onNext(ProcessingRequest request) {
                if (request.hasRequestHeaders()) {
                  // 1. Send request headers response to activate the call
                  responseObserver.onNext(ProcessingResponse.newBuilder()
                      .setRequestHeaders(HeadersResponse.newBuilder().build())
                      .build());
                  
                  // 2. Schedule the immediate response to be sent after 2 seconds
                  @SuppressWarnings("unused")
                  java.util.concurrent.ScheduledFuture<?> unused =
                      fakeClock.getScheduledExecutorService().schedule(() -> {
                        responseObserver.onNext(ProcessingResponse.newBuilder()
                            .setImmediateResponse(
                                ImmediateResponse.newBuilder()
                                    .setGrpcStatus(
                                        io.envoyproxy.envoy.service.ext_proc
                                            .v3.GrpcStatus.newBuilder()
                                            .setStatus(Status.UNAUTHENTICATED.getCode().value())
                                            .build())
                                    .build())
                            .build());
                      }, 2, TimeUnit.SECONDS);
                }
              }

              @Override
              public void onError(Throwable t) {
              }

              @Override
              public void onCompleted() {
              }
            };
          }
        })
        .executor(fakeClock.getScheduledExecutorService())
        .build().start());

    CachedChannelManager channelManager = new CachedChannelManager(config -> {
      return grpcCleanup.register(
          InProcessChannelBuilder.forName(extProcServerName)
              .executor(fakeClock.getScheduledExecutorService())
              .build());
    });

    ExternalProcessorClientInterceptor interceptor = new ExternalProcessorClientInterceptor(
        filterConfig, channelManager, scheduler, FAKE_CONTEXT);

    ManagedChannel dataPlaneChannel = grpcCleanup.register(
        InProcessChannelBuilder.forName(dataPlaneServerName)
            .executor(fakeClock.getScheduledExecutorService())
            .build());

    try {
      final AtomicReference<Status> closedStatus = new AtomicReference<>();
      final CountDownLatch closedLatch = new CountDownLatch(1);
      ClientCall.Listener<String> appListener = new ClientCall.Listener<String>() {
        @Override public void onClose(Status status, Metadata trailers) {
          closedStatus.set(status);
          closedLatch.countDown();
        }
      };
      
      CallOptions callOptions =
          DEFAULT_CALL_OPTIONS.withExecutor(fakeClock.getScheduledExecutorService());
      ClientCall<String, String> proxyCall =
          interceptCall(interceptor, METHOD_SAY_HELLO, callOptions, dataPlaneChannel);
      proxyCall.start(appListener, new Metadata());

      for (int i = 0; i < 1000 && closedLatch.getCount() > 0; i++) {
        fakeClock.forwardTime(1, TimeUnit.SECONDS);
        Thread.sleep(1);
      }
      // Verify app listener fails closed with INTERNAL when ext_proc violates
      // disable_immediate_response while holding the buffered trailers-only response.
      assertThat(closedLatch.await(5, TimeUnit.SECONDS)).isTrue();
      assertThat(closedStatus.get().getCode()).isEqualTo(Status.Code.INTERNAL);
      assertThat(closedStatus.get().getCause()).isNotNull();
      assertThat(closedStatus.get().getCause().getMessage())
          .contains("Immediate response is disabled");
      
      proxyCall.cancel("Cleanup", null);
    } finally {
      dataPlaneChannel.shutdownNow();
      extProcServer.shutdownNow();
      for (int i = 0;
          i < 100 && (!dataPlaneChannel.isTerminated() || !extProcServer.isTerminated());
          i++) {
        fakeClock.forwardTime(1, TimeUnit.SECONDS);
        Thread.sleep(1);
      }
      channelManager.close();
    }
  }

  @Test
  @SuppressWarnings("unchecked")
  public void givenImmediateResponseInTrailers_whenReceived_thenDataPlaneCallStatusIsOverridden()
      throws Exception {
    ExternalProcessor proto = ExternalProcessor.newBuilder()
        .setGrpcService(GrpcService.newBuilder()
            .setGoogleGrpc(GrpcService.GoogleGrpc.newBuilder()
                .setTargetUri("in-process:///" + extProcServerName)
                .addChannelCredentialsPlugin(Any.newBuilder()
                    .setTypeUrl("type.googleapis.com/envoy.extensions.grpc_service." 
                + "channel_credentials.insecure.v3.InsecureCredentials")
                    .build())
                .build())
            .build())
        .setProcessingMode(ProcessingMode.newBuilder()
            .setResponseTrailerMode(ProcessingMode.HeaderSendMode.SEND).build())
        .build();
    ConfigOrError<ExternalProcessorFilterConfig> configOrError =
        provider.parseFilterConfig(Any.pack(proto), filterContext);
    assertThat(configOrError.errorDetail).isNull();
    ExternalProcessorFilterConfig filterConfig = configOrError.config;

    // External Processor Server
    ExternalProcessorGrpc.ExternalProcessorImplBase extProcImpl;
    extProcImpl = new ExternalProcessorGrpc.ExternalProcessorImplBase() {
      @Override
      @SuppressWarnings("unchecked")
      public StreamObserver<ProcessingRequest> process(
          final StreamObserver<ProcessingResponse> responseObserver) {
        ((ServerCallStreamObserver<ProcessingResponse>) responseObserver).request(100);
        return new StreamObserver<ProcessingRequest>() {
          @Override
          public void onNext(ProcessingRequest request) {
            if (request.hasRequestHeaders()) {
              synchronized (responseObserver) {
                responseObserver.onNext(ProcessingResponse.newBuilder()
                    .setRequestHeaders(HeadersResponse.newBuilder()
                        .setResponse(CommonResponse.newBuilder().build())
                        .build())
                    .build());
              }
            } else if (request.hasResponseHeaders()) {
              synchronized (responseObserver) {
                responseObserver.onNext(ProcessingResponse.newBuilder()
                    .setResponseHeaders(HeadersResponse.newBuilder()
                        .setResponse(CommonResponse.newBuilder().build())
                        .build())
                    .build());
              }
            } else if (request.hasResponseTrailers()) {
              new Thread(() -> {
                synchronized (responseObserver) {
                  responseObserver.onNext(
                      ProcessingResponse.newBuilder()
                          .setImmediateResponse(
                              ImmediateResponse.newBuilder()
                                  .setGrpcStatus(
                                      io.envoyproxy.envoy.service.ext_proc.v3.GrpcStatus
                                          .newBuilder()
                                          .setStatus(Status.DATA_LOSS.getCode().value())
                                          .build())
                                  .setDetails("Sidecar detected data loss")
                                  .setHeaders(
                                      io.envoyproxy.envoy.service.ext_proc.v3.HeaderMutation
                                          .newBuilder()
                                          .addSetHeaders(
                                              io.envoyproxy.envoy.config.core.v3.HeaderValueOption
                                                  .newBuilder()
                                                  .setHeader(
                                                      io.envoyproxy.envoy.config.core.v3.HeaderValue
                                                          .newBuilder()
                                                          .setKey("x-sidecar-extra")
                                                          .setValue("true")
                                                          .build())
                                                  .build())
                                          .build())
                                  .build())
                          .build());
                  responseObserver.onCompleted();
                }
              }).start();
            }
          }

          @Override
          public void onError(Throwable t) {
          }

          @Override
          public void onCompleted() {
          }
        };
      }
    };
    grpcCleanup.register(InProcessServerBuilder.forName(extProcServerName)
        .addService(extProcImpl)
        .directExecutor()
        .build().start());

    CachedChannelManager channelManager = new CachedChannelManager(config -> {
      return grpcCleanup.register(
          InProcessChannelBuilder.forName(extProcServerName).directExecutor().build());
    });

    ExternalProcessorClientInterceptor interceptor = new ExternalProcessorClientInterceptor(
        filterConfig, channelManager, scheduler, FAKE_CONTEXT);

    dataPlaneServiceRegistry.addService(ServerServiceDefinition.builder("test.TestService")
        .addMethod(METHOD_SAY_HELLO, ServerCalls.asyncUnaryCall(
            (request, responseObserver) -> {
              responseObserver.onNext("Hello " + request);
              responseObserver.onCompleted();
            }))
        .build());

    ManagedChannel dataPlaneChannel = grpcCleanup.register(
        InProcessChannelBuilder.forName(dataPlaneServerName).directExecutor().build());

    final AtomicReference<Status> closedStatus = new AtomicReference<>();
    final AtomicReference<Metadata> closedTrailers = new AtomicReference<>();
    final CountDownLatch closedLatch = new CountDownLatch(1);
    ClientCall.Listener<String> appListener = new ClientCall.Listener<String>() {
      @Override public void onClose(Status status, Metadata trailers) {
        closedStatus.set(status);
        closedTrailers.set(trailers);
        closedLatch.countDown();
      }
    };
    
    CallOptions callOptions = DEFAULT_CALL_OPTIONS.withExecutor(MoreExecutors.directExecutor());
    ClientCall<String, String> proxyCall =
        interceptCall(interceptor, METHOD_SAY_HELLO, callOptions, dataPlaneChannel);
    proxyCall.start(appListener, new Metadata());

    // Request message to allow the call to complete
    proxyCall.request(1);
    proxyCall.sendMessage("test");
    proxyCall.halfClose();

    // Verify application receives the OVERRIDDEN status and merged trailers
    assertThat(closedLatch.await(5, TimeUnit.SECONDS)).isTrue();
    
    assertThat(closedStatus.get().getCode()).isEqualTo(Status.Code.DATA_LOSS);
    assertThat(closedStatus.get().getDescription()).isEqualTo("Sidecar detected data loss");
    assertThat(
            closedTrailers
                .get()
                .get(Metadata.Key.of("x-sidecar-extra", Metadata.ASCII_STRING_MARSHALLER)))
        .isEqualTo("true");
    
    proxyCall.cancel("Cleanup", null);
    channelManager.close();
  }

  // --- Category 18: Resource Management ---

  @Test
  public void givenFilter_whenClosed_thenCachedChannelManagerIsClosed() throws Exception {
    CachedChannelManager mockChannelManager = Mockito.mock(CachedChannelManager.class);
    
    ExternalProcessorFilter filter = new ExternalProcessorFilter(FAKE_CONTEXT, mockChannelManager);
    
    filter.close();
    
    Mockito.verify(mockChannelManager).close();
  }

  // --- Category 19: Data plane rpc cancellation ---

  @Test
  @SuppressWarnings("unchecked")
  public void givenActiveRpc_whenDataPlaneCallCancelled_thenExtProcStreamIsErrored()
      throws Exception {
    ExternalProcessor proto = ExternalProcessor.newBuilder()
        .setGrpcService(GrpcService.newBuilder()
            .setGoogleGrpc(GrpcService.GoogleGrpc.newBuilder()
                .setTargetUri("in-process:///" + extProcServerName)
                .addChannelCredentialsPlugin(Any.newBuilder()
                    .setTypeUrl("type.googleapis.com/envoy.extensions.grpc_service." 
                + "channel_credentials.insecure.v3.InsecureCredentials")
                    .build())
                .build())
            .build())
        .build();
    ConfigOrError<ExternalProcessorFilterConfig> configOrError =
        provider.parseFilterConfig(Any.pack(proto), filterContext);
    assertThat(configOrError.errorDetail).isNull();
    ExternalProcessorFilterConfig filterConfig = configOrError.config;

    // External Processor Server
    final CountDownLatch cancelLatch = new CountDownLatch(1);
    ExternalProcessorGrpc.ExternalProcessorImplBase extProcImpl;
    extProcImpl = new ExternalProcessorGrpc.ExternalProcessorImplBase() {
      @Override
      @SuppressWarnings("unchecked")
      public StreamObserver<ProcessingRequest> process(
          final StreamObserver<ProcessingResponse> responseObserver) {
        ((ServerCallStreamObserver<ProcessingResponse>) responseObserver).request(100);
        return new StreamObserver<ProcessingRequest>() {
          @Override
          public void onNext(ProcessingRequest request) {
            if (request.hasRequestHeaders()) {
              responseObserver.onNext(ProcessingResponse.newBuilder()
                  .setRequestHeaders(HeadersResponse.newBuilder().build())
                  .build());
            }
          }

          @Override
          public void onError(Throwable t) {
            cancelLatch.countDown();
          }

          @Override
          public void onCompleted() {
          }
        };
      }
    };
    grpcCleanup.register(InProcessServerBuilder.forName(extProcServerName)
        .addService(extProcImpl)
        .directExecutor()
        .build().start());

    CachedChannelManager channelManager = new CachedChannelManager(config -> {
      return grpcCleanup.register(
          InProcessChannelBuilder.forName(extProcServerName).directExecutor().build());
    });

    ExternalProcessorClientInterceptor interceptor = new ExternalProcessorClientInterceptor(
        filterConfig, channelManager, scheduler, FAKE_CONTEXT);

    dataPlaneServiceRegistry.addService(ServerServiceDefinition.builder("test.TestService")
        .addMethod(METHOD_SAY_HELLO, ServerCalls.asyncUnaryCall(
            (request, responseObserver) -> {
              // No-op
            }))
        .build());

    ManagedChannel dataPlaneChannel =
        grpcCleanup.register(
            InProcessChannelBuilder.forName(dataPlaneServerName).directExecutor().build());

    CallOptions callOptions = DEFAULT_CALL_OPTIONS.withExecutor(MoreExecutors.directExecutor());
    ClientCall<String, String> proxyCall =
        interceptCall(interceptor, METHOD_SAY_HELLO, callOptions, dataPlaneChannel);
    proxyCall.start(new ClientCall.Listener<String>() {}, new Metadata());

    // Wait for activation
    for (int i = 0; i < 50 && !proxyCall.isReady(); i++) {
      fakeClock.forwardTime(100, TimeUnit.MILLISECONDS);
      Thread.sleep(10);
    }
    assertThat(proxyCall.isReady()).isTrue();

    // Application cancels the RPC
    proxyCall.cancel("User cancelled", null);

    // Verify sidecar stream also cancelled
    assertThat(cancelLatch.await(5, TimeUnit.SECONDS)).isTrue();
    
    channelManager.close();
  }

  // --- Category 20: Flow Control when side stream is full ---

  @Test
  @SuppressWarnings("unchecked")
  public void givenObservabilityModeFalse_whenExtProcBusy_thenIsReadyReturnsFalse()
      throws Exception {
    ExternalProcessor proto = ExternalProcessor.newBuilder()
        .setGrpcService(GrpcService.newBuilder()
            .setGoogleGrpc(GrpcService.GoogleGrpc.newBuilder()
                .setTargetUri("in-process:///" + extProcServerName)
                .addChannelCredentialsPlugin(Any.newBuilder()
                    .setTypeUrl("type.googleapis.com/envoy.extensions.grpc_service." 
                + "channel_credentials.insecure.v3.InsecureCredentials")
                    .build())
                .build())
            .build())
        .setObservabilityMode(false)
        .build();
    ConfigOrError<ExternalProcessorFilterConfig> configOrError =
        provider.parseFilterConfig(Any.pack(proto), filterContext);
    assertThat(configOrError.errorDetail).isNull();
    ExternalProcessorFilterConfig filterConfig = configOrError.config;

    final List<ProcessingRequest> extProcRequests =
        new java.util.concurrent.CopyOnWriteArrayList<>();
    // Sidecar server
    final CountDownLatch sidecarActionLatch = new CountDownLatch(1);
    ExternalProcessorGrpc.ExternalProcessorImplBase extProcImpl;
    extProcImpl = new ExternalProcessorGrpc.ExternalProcessorImplBase() {
      @Override
      @SuppressWarnings("unchecked")
      public StreamObserver<ProcessingRequest> process(
          final StreamObserver<ProcessingResponse> responseObserver) {
        ((ServerCallStreamObserver<ProcessingResponse>) responseObserver).request(100);
        return new StreamObserver<ProcessingRequest>() {
          @Override
          public void onNext(ProcessingRequest request) {
            extProcRequests.add(request);
            new Thread(() -> {
              if (request.hasRequestHeaders()) {
                sidecarActionLatch.countDown();
                synchronized (responseObserver) {
                  responseObserver.onNext(ProcessingResponse.newBuilder()
                      .setRequestHeaders(HeadersResponse.newBuilder().build())
                      .build());
                }
              }
            }).start();
          }

          @Override
          public void onError(Throwable t) {
          }

          @Override
          public void onCompleted() {
            new Thread(() -> {
              synchronized (responseObserver) {
                responseObserver.onCompleted();
              }
            }).start();
          }
        };
      }
    };
    grpcCleanup.register(InProcessServerBuilder.forName(extProcServerName)
        .addService(extProcImpl)
        .directExecutor()
        .build().start());

    final AtomicBoolean sidecarReady = new AtomicBoolean(true);
    final AtomicBoolean dataPlaneReady = new AtomicBoolean(true);

    CachedChannelManager channelManager = new CachedChannelManager(config -> {
      return grpcCleanup.register(
          InProcessChannelBuilder.forName(extProcServerName)
              .directExecutor()
              .intercept(new ClientInterceptor() {
                @Override
                public <ReqT, RespT> ClientCall<ReqT, RespT> interceptCall(
                    MethodDescriptor<ReqT, RespT> method, CallOptions callOptions, Channel next) {
                  return new io.grpc.ForwardingClientCall.SimpleForwardingClientCall<ReqT, RespT>(
                      next.newCall(method, callOptions)) {
                    @Override
                    public boolean isReady() {
                      return sidecarReady.get();
                    }
                  };
                }
              })
              .build());
    });

    ExternalProcessorClientInterceptor interceptor = new ExternalProcessorClientInterceptor(
        filterConfig, channelManager, scheduler, FAKE_CONTEXT);

    dataPlaneServiceRegistry.addService(ServerServiceDefinition.builder("test.TestService")
        .addMethod(METHOD_SAY_HELLO, ServerCalls.asyncUnaryCall(
            (request, responseObserver) -> {
              responseObserver.onNext("Hello");
              responseObserver.onCompleted();
            }))
        .build());

    ManagedChannel dataPlaneChannel = grpcCleanup.register(
        InProcessChannelBuilder.forName(dataPlaneServerName)
            .directExecutor()
            .intercept(new ClientInterceptor() {
                @Override
                public <ReqT, RespT> ClientCall<ReqT, RespT> interceptCall(
                    MethodDescriptor<ReqT, RespT> method, CallOptions callOptions, Channel next) {
                  return new io.grpc.ForwardingClientCall.SimpleForwardingClientCall<ReqT, RespT>(
                      next.newCall(method, callOptions)) {
                    @Override
                    public boolean isReady() {
                      return dataPlaneReady.get() && super.isReady();
                    }
                  };
                }
            })
            .build());

    CallOptions callOptions2 = DEFAULT_CALL_OPTIONS.withExecutor(MoreExecutors.directExecutor());
    ClientCall<String, String> proxyCall =
        interceptCall(interceptor, METHOD_SAY_HELLO, callOptions2, dataPlaneChannel);
    proxyCall.start(new ClientCall.Listener<String>() {}, new Metadata());

    // Wait for activation
    assertThat(sidecarActionLatch.await(5, TimeUnit.SECONDS)).isTrue();
    for (int i = 0; i < 50 && !proxyCall.isReady(); i++) {
      fakeClock.forwardTime(100, TimeUnit.MILLISECONDS);
      Thread.sleep(10);
    }
    assertThat(proxyCall.isReady()).isTrue();

    // Sidecar becomes busy -> proxyCall becomes busy
    sidecarReady.set(false);
    assertThat(proxyCall.isReady()).isFalse();

    // Sidecar becomes ready, but Data Plane is busy -> proxyCall is STILL ready because Normal Mode
    sidecarReady.set(true);
    dataPlaneReady.set(false);
    assertThat(proxyCall.isReady()).isTrue();

    assertThat(extProcRequests).isNotEmpty();
    for (ProcessingRequest request : extProcRequests) {
      assertThat(request.getObservabilityMode()).isFalse();
    }

    proxyCall.cancel("Cleanup", null);
    channelManager.close();
  }

  @Test
  @SuppressWarnings("unchecked")
  public void givenObservabilityModeFalse_whenExtProcBusy_thenAppRequestsAreBuffered()
      throws Exception {
    ExternalProcessor proto = ExternalProcessor.newBuilder()
        .setGrpcService(GrpcService.newBuilder()
            .setGoogleGrpc(GrpcService.GoogleGrpc.newBuilder()
                .setTargetUri("in-process:///" + extProcServerName)
                .addChannelCredentialsPlugin(Any.newBuilder()
                    .setTypeUrl("type.googleapis.com/envoy.extensions.grpc_service." 
                + "channel_credentials.insecure.v3.InsecureCredentials")
                    .build())
                .build())
            .build())
        .setProcessingMode(ProcessingMode.newBuilder()
            .setResponseBodyMode(ProcessingMode.BodySendMode.GRPC)
            .setResponseTrailerMode(ProcessingMode.HeaderSendMode.SEND)
            .build())
        .setObservabilityMode(false)
        .build();
    ConfigOrError<ExternalProcessorFilterConfig> configOrError =
        provider.parseFilterConfig(Any.pack(proto), filterContext);
    assertThat(configOrError.errorDetail).isNull();
    ExternalProcessorFilterConfig filterConfig = configOrError.config;

    // Sidecar server
    final CountDownLatch sidecarActionLatch = new CountDownLatch(1);
    ExternalProcessorGrpc.ExternalProcessorImplBase extProcImpl;
    extProcImpl = new ExternalProcessorGrpc.ExternalProcessorImplBase() {
      @Override
      @SuppressWarnings("unchecked")
      public StreamObserver<ProcessingRequest> process(
          final StreamObserver<ProcessingResponse> responseObserver) {
        ((ServerCallStreamObserver<ProcessingResponse>) responseObserver).request(100);
        return new StreamObserver<ProcessingRequest>() {
          @Override
          public void onNext(ProcessingRequest request) {
            new Thread(() -> {
              if (request.hasRequestHeaders()) {
                sidecarActionLatch.countDown();
                synchronized (responseObserver) {
                  responseObserver.onNext(ProcessingResponse.newBuilder()
                      .setRequestHeaders(HeadersResponse.newBuilder().build())
                      .build());
                }
              }
            }).start();
          }

          @Override
          public void onError(Throwable t) {
          }

          @Override
          public void onCompleted() {
            new Thread(() -> {
              synchronized (responseObserver) {
                responseObserver.onCompleted();
              }
            }).start();
          }
        };
      }
    };
    grpcCleanup.register(InProcessServerBuilder.forName(extProcServerName)
        .addService(extProcImpl)
        .directExecutor()
        .build().start());

    final AtomicBoolean sidecarReady = new AtomicBoolean(true);
    final AtomicReference<ClientCall.Listener<ProcessingResponse>> sidecarListenerRef =
        new AtomicReference<>();
    CachedChannelManager channelManager = new CachedChannelManager(config -> {
      return grpcCleanup.register(
          InProcessChannelBuilder.forName(extProcServerName)
              .directExecutor()
              .intercept(new ClientInterceptor() {
                @Override
                public <ReqT, RespT> ClientCall<ReqT, RespT> interceptCall(
                    MethodDescriptor<ReqT, RespT> method, CallOptions callOptions, Channel next) {
                  return new io.grpc.ForwardingClientCall.SimpleForwardingClientCall<ReqT, RespT>(
                      next.newCall(method, callOptions)) {
                    @Override
                    public void start(Listener<RespT> responseListener, Metadata headers) {
                      sidecarListenerRef.set((Listener<ProcessingResponse>) responseListener);
                      super.start(responseListener, headers);
                    }

                    @Override
                    public boolean isReady() {
                      return sidecarReady.get();
                    }
                  };
                }
              })
              .build());
    });

    ExternalProcessorClientInterceptor interceptor = new ExternalProcessorClientInterceptor(
        filterConfig, channelManager, scheduler, FAKE_CONTEXT);

    dataPlaneServiceRegistry.addService(ServerServiceDefinition.builder("test.TestService")
        .addMethod(METHOD_SAY_HELLO, ServerCalls.asyncUnaryCall(
            (request, responseObserver) -> {
              responseObserver.onNext("Hello");
              responseObserver.onCompleted();
            }))
        .build());

    final AtomicInteger dataPlaneRequestCount = new AtomicInteger(0);
    ManagedChannel dataPlaneChannel = grpcCleanup.register(
        InProcessChannelBuilder.forName(dataPlaneServerName)
            .directExecutor()
            .intercept(new ClientInterceptor() {
                @Override
                public <ReqT, RespT> ClientCall<ReqT, RespT> interceptCall(
                    MethodDescriptor<ReqT, RespT> method, CallOptions callOptions, Channel next) {
                  return new io.grpc.ForwardingClientCall.SimpleForwardingClientCall<ReqT, RespT>(
                      next.newCall(method, callOptions)) {
                    @Override
                    public void request(int numMessages) {
                      dataPlaneRequestCount.addAndGet(numMessages);
                      super.request(numMessages);
                    }
                  };
                }
            })
            .build());

    CallOptions callOptions = DEFAULT_CALL_OPTIONS.withExecutor(MoreExecutors.directExecutor());
    ClientCall<String, String> proxyCall =
        interceptCall(interceptor, METHOD_SAY_HELLO, callOptions, dataPlaneChannel);
    proxyCall.start(new ClientCall.Listener<String>() {}, new Metadata());

    // Wait for activation
    assertThat(sidecarActionLatch.await(5, TimeUnit.SECONDS)).isTrue();
    for (int i = 0; i < 50 && !proxyCall.isReady(); i++) {
      fakeClock.forwardTime(100, TimeUnit.MILLISECONDS);
      Thread.sleep(10);
    }
    assertThat(proxyCall.isReady()).isTrue();

    // Sidecar busy -> request(5) should be buffered
    sidecarReady.set(false);
    proxyCall.request(5);
    assertThat(dataPlaneRequestCount.get()).isEqualTo(0);

    // Sidecar becomes ready -> buffered requests should be drained
    sidecarReady.set(true);
    sidecarListenerRef.get().onReady();
    
    long startTime2 = System.currentTimeMillis();
    while (dataPlaneRequestCount.get() < 5 && System.currentTimeMillis() - startTime2 < 5000) {
      fakeClock.forwardTime(1, TimeUnit.SECONDS);
      Thread.sleep(10);
    }
    assertThat(dataPlaneRequestCount.get()).isEqualTo(5);

    proxyCall.cancel("Cleanup", null);
    channelManager.close();
  }

  // --- Category 21: Streaming Completeness (Client & Bi-Di) ---

  @Test
  @SuppressWarnings({"unchecked", "FutureReturnValueIgnored"})
  public void givenClientStreamingRpc_whenExtProcMutatesAll_thenAllTargetsReceiveMutatedData()
      throws Exception {
    String uniqueExtProcServerName =
        "extProc-client-stream-" + InProcessServerBuilder.generateName();
    String uniqueDataPlaneServerName =
        "dataPlane-client-stream-" + InProcessServerBuilder.generateName();
    ExternalProcessor proto = createBaseProto(uniqueExtProcServerName)
        .setProcessingMode(ProcessingMode.newBuilder()
            .setRequestHeaderMode(ProcessingMode.HeaderSendMode.SEND)
            .setRequestBodyMode(ProcessingMode.BodySendMode.GRPC)
            .setResponseHeaderMode(ProcessingMode.HeaderSendMode.SEND)
            .setResponseBodyMode(ProcessingMode.BodySendMode.GRPC)
            .setResponseTrailerMode(ProcessingMode.HeaderSendMode.SEND)
            .build())
        .build();
    ConfigOrError<ExternalProcessorFilterConfig> configOrError =
        provider.parseFilterConfig(Any.pack(proto), filterContext);
    assertThat(configOrError.errorDetail).isNull();
    ExternalProcessorFilterConfig filterConfig = configOrError.config;

    final Metadata.Key<String> reqKey =
        Metadata.Key.of("req-mutated", Metadata.ASCII_STRING_MARSHALLER);

    final List<String> receivedPhases = Collections.synchronizedList(new ArrayList<>());
    final CountDownLatch sidecarActionLatch = new CountDownLatch(6);
    final ExecutorService sidecarResponseExecutor = Executors.newSingleThreadExecutor();
    // External Processor Server
    ExternalProcessorGrpc.ExternalProcessorImplBase extProcImpl;
    extProcImpl = new ExternalProcessorGrpc.ExternalProcessorImplBase() {
      @Override
      public StreamObserver<ProcessingRequest> process(
          final StreamObserver<ProcessingResponse> responseObserver) {
        return new StreamObserver<ProcessingRequest>() {
          @Override
          public void onNext(ProcessingRequest request) {
            sidecarResponseExecutor.submit(() -> {
              synchronized (responseObserver) {
                ProcessingResponse.Builder resp = ProcessingResponse.newBuilder();
                if (request.hasRequestHeaders()) {
                  receivedPhases.add("REQ_HEADERS");
                  resp.setRequestHeaders(
                      HeadersResponse.newBuilder()
                          .setResponse(
                              CommonResponse.newBuilder()
                                  .setHeaderMutation(
                                      HeaderMutation.newBuilder()
                                          .addSetHeaders(
                                              io.envoyproxy.envoy.config.core.v3.HeaderValueOption
                                                  .newBuilder()
                                                  .setHeader(
                                                      io.envoyproxy.envoy.config.core.v3.HeaderValue
                                                          .newBuilder()
                                                          .setKey("req-mutated")
                                                          .setValue("true")
                                                          .build())
                                                  .build())
                                          .build())
                                  .build())
                          .build());
                } else if (request.hasRequestBody()) {
                  if (request.getRequestBody().getEndOfStream()
                      || request.getRequestBody().getEndOfStreamWithoutMessage()) {
                    receivedPhases.add("REQ_BODY_EOS");
                    resp.setRequestBody(
                        BodyResponse.newBuilder()
                            .setResponse(
                                CommonResponse.newBuilder()
                                    .setBodyMutation(
                                        BodyMutation.newBuilder()
                                            .setStreamedResponse(
                                                StreamedBodyResponse.newBuilder()
                                                    .setEndOfStream(true)
                                                    .setEndOfStreamWithoutMessage(
                                                        request.getRequestBody()
                                                            .getEndOfStreamWithoutMessage())
                                                    .build())
                                            .build())
                                    .build())
                            .build());
                  } else {
                    receivedPhases.add("REQ_BODY_MSG");
                    resp.setRequestBody(
                        BodyResponse.newBuilder()
                            .setResponse(
                                CommonResponse.newBuilder()
                                    .setBodyMutation(
                                        BodyMutation.newBuilder()
                                            .setStreamedResponse(
                                                StreamedBodyResponse.newBuilder()
                                                    .setBody(ByteString.copyFromUtf8(
                                                        "MutatedRequest"))
                                                    .build())
                                            .build())
                                    .build())
                            .build());
                  }
                } else if (request.hasResponseHeaders()) {
                  receivedPhases.add("RESP_HEADERS");
                  resp.setResponseHeaders(HeadersResponse.newBuilder().build());
                } else if (request.hasResponseBody()) {
                  receivedPhases.add("RESP_BODY");
                  resp.setResponseBody(BodyResponse.newBuilder()
                      .setResponse(CommonResponse.newBuilder()
                          .setBodyMutation(BodyMutation.newBuilder()
                              .setStreamedResponse(StreamedBodyResponse.newBuilder()
                                  .setBody(request.getResponseBody().getBody())
                                  .build())
                              .build())
                          .build())
                      .build());
                } else if (request.hasResponseTrailers()) {
                  receivedPhases.add("RESP_TRAILERS");
                  resp.setResponseTrailers(TrailersResponse.newBuilder().build());
                  responseObserver.onNext(resp.build());
                  responseObserver.onCompleted();
                  sidecarActionLatch.countDown();
                  return;
                }
                responseObserver.onNext(resp.build());
                sidecarActionLatch.countDown();
              }
            });
          }

          @Override
          public void onError(Throwable t) {
          }

          @Override
          public void onCompleted() {
            responseObserver.onCompleted();
          }
        };
      }
    };
    final ExecutorService testExecutor = Executors.newFixedThreadPool(20);
    final ExecutorService sidecarExecutor = Executors.newSingleThreadExecutor();
    grpcCleanup.register(InProcessServerBuilder.forName(uniqueExtProcServerName)
        .addService(extProcImpl).executor(sidecarExecutor).build().start());

    // Data Plane Server (Client Streaming)
    final AtomicReference<Metadata> serverReceivedHeaders = new AtomicReference<>();
    final AtomicReference<String> serverReceivedBody = new AtomicReference<>();
    MutableHandlerRegistry uniqueRegistry = new MutableHandlerRegistry();
    uniqueRegistry.addService(ServerInterceptors.intercept(
        ServerServiceDefinition.builder("test.TestService")
            .addMethod(METHOD_CLIENT_STREAMING, ServerCalls.asyncClientStreamingCall(
                new ServerCalls.ClientStreamingMethod<String, String>() {
                  @Override
                  public StreamObserver<String> invoke(StreamObserver<String> responseObserver) {
                    return new StreamObserver<String>() {
                      @Override
                      public void onNext(String value) {
                        serverReceivedBody.set(value);
                      }

                      @Override
                      public void onError(Throwable t) {
                      }

                      @Override
                      public void onCompleted() {
                        responseObserver.onNext("Ack");
                        responseObserver.onCompleted();
                      }
                    };
                  }
                }))
            .build(),
        new ServerInterceptor() {
          @Override
          public <ReqT, RespT> ServerCall.Listener<ReqT> interceptCall(
              ServerCall<ReqT, RespT> call, Metadata headers, ServerCallHandler<ReqT, RespT> next) {
            serverReceivedHeaders.set(headers);
            return next.startCall(call, headers);
          }
        }));
    grpcCleanup.register(InProcessServerBuilder.forName(uniqueDataPlaneServerName)
        .fallbackHandlerRegistry(uniqueRegistry)
        .executor(testExecutor)
        .build().start());

    ManagedChannel dataPlaneChannel =
        grpcCleanup.register(
            InProcessChannelBuilder.forName(uniqueDataPlaneServerName)
                .executor(testExecutor)
                .build());
    CachedChannelManager channelManager = new CachedChannelManager(config -> {
      return grpcCleanup.register(
          InProcessChannelBuilder.forName(uniqueExtProcServerName)
              .executor(testExecutor)
              .build());
    });
    ScheduledExecutorService sidecarRealScheduler = Executors.newSingleThreadScheduledExecutor();
    ExternalProcessorClientInterceptor interceptor = new ExternalProcessorClientInterceptor(
        filterConfig, channelManager, sidecarRealScheduler, FAKE_CONTEXT);

    final CountDownLatch finishLatch = new CountDownLatch(1);
    final AtomicReference<Metadata> headersFromInterceptor = new AtomicReference<>();
    Channel interceptingChannel =
        io.grpc.ClientInterceptors.intercept(
            dataPlaneChannel,
            new ClientInterceptor() {
              @Override
              public <ReqT, RespT> ClientCall<ReqT, RespT> interceptCall(
                  MethodDescriptor<ReqT, RespT> method, CallOptions callOptions, Channel next) {
                return new io.grpc.ForwardingClientCall.SimpleForwardingClientCall<ReqT, RespT>(
                    next.newCall(method, callOptions)) {
                  @Override
                  public void start(Listener<RespT> responseListener, Metadata headers) {
                    super.start(
                        new io.grpc.ForwardingClientCallListener
                            .SimpleForwardingClientCallListener<RespT>(responseListener) {
                          @Override
                          public void onHeaders(Metadata headers) {
                            headersFromInterceptor.set(headers);
                            super.onHeaders(headers);
                          }
                        }, headers);
                  }
                };
              }
            });

    final AtomicReference<String> clientReceivedBody = new AtomicReference<>();
    StreamObserver<String> requestObserver = ClientCalls.asyncClientStreamingCall(
        interceptCall(interceptor, 
            METHOD_CLIENT_STREAMING,
            DEFAULT_CALL_OPTIONS.withExecutor(testExecutor),
            interceptingChannel),
        new StreamObserver<String>() {
          @Override
          public void onNext(String value) {
            clientReceivedBody.set(value);
          }

          @Override
          public void onError(Throwable t) {
            finishLatch.countDown();
          }

          @Override
          public void onCompleted() {
            finishLatch.countDown();
          }
        });

    requestObserver.onNext("OriginalRequest");
    requestObserver.onCompleted();

    if (!sidecarActionLatch.await(10, TimeUnit.SECONDS)) {
      throw new AssertionError("Sidecar actions failed. Received: " + receivedPhases);
    }
    assertThat(finishLatch.await(5, TimeUnit.SECONDS)).isTrue();
    
    List<String> expectedPhases =
        Arrays.asList(
            "REQ_HEADERS",
            "REQ_BODY_MSG",
            "REQ_BODY_EOS",
            "RESP_HEADERS",
            "RESP_BODY",
            "RESP_TRAILERS");
    assertThat(receivedPhases).containsExactlyElementsIn(expectedPhases).inOrder();

    assertThat(serverReceivedHeaders.get().get(reqKey)).isEqualTo("true");
    assertThat(serverReceivedBody.get()).isEqualTo("MutatedRequest");
    assertThat(clientReceivedBody.get()).isEqualTo("Ack");

    sidecarRealScheduler.shutdown();
    sidecarResponseExecutor.shutdown();
    testExecutor.shutdown();
    sidecarExecutor.shutdown();
    channelManager.close();
  }

  @Test
  @SuppressWarnings({"unchecked", "FutureReturnValueIgnored"})
  public void givenBidiStreamingRpc_whenExtProcMutatesAll_thenAllTargetsReceiveMutatedData()
      throws Exception {
    String uniqueExtProcServerName =
        "extProc-bidi-stream-" + InProcessServerBuilder.generateName();
    String uniqueDataPlaneServerName =
        "dataPlane-bidi-stream-" + InProcessServerBuilder.generateName();
    ExternalProcessor proto = createBaseProto(uniqueExtProcServerName)
        .setProcessingMode(ProcessingMode.newBuilder()
            .setRequestHeaderMode(ProcessingMode.HeaderSendMode.SEND)
            .setRequestBodyMode(ProcessingMode.BodySendMode.GRPC)
            .setResponseHeaderMode(ProcessingMode.HeaderSendMode.SEND)
            .setResponseBodyMode(ProcessingMode.BodySendMode.GRPC)
            .setResponseTrailerMode(ProcessingMode.HeaderSendMode.SEND)
            .build())
        .build();
    ConfigOrError<ExternalProcessorFilterConfig> configOrError =
        provider.parseFilterConfig(Any.pack(proto), filterContext);
    assertThat(configOrError.errorDetail).isNull();
    ExternalProcessorFilterConfig filterConfig = configOrError.config;

    final Metadata.Key<String> reqKey =
        Metadata.Key.of("req-mutated", Metadata.ASCII_STRING_MARSHALLER);

    final List<String> receivedPhases = Collections.synchronizedList(new ArrayList<>());
    final CountDownLatch sidecarBidiLatch = new CountDownLatch(6);
    final ExecutorService bidiSidecarResponseExecutor = Executors.newSingleThreadExecutor();
    // External Processor Server
    ExternalProcessorGrpc.ExternalProcessorImplBase bidiExtProcImpl;
    bidiExtProcImpl = new ExternalProcessorGrpc.ExternalProcessorImplBase() {
      @Override
      public StreamObserver<ProcessingRequest> process(
          final StreamObserver<ProcessingResponse> responseObserver) {
        return new StreamObserver<ProcessingRequest>() {
          @Override
          public void onNext(ProcessingRequest request) {
            bidiSidecarResponseExecutor.submit(() -> {
              synchronized (responseObserver) {
                ProcessingResponse.Builder resp = ProcessingResponse.newBuilder();
                if (request.hasRequestHeaders()) {
                  receivedPhases.add("REQ_HEADERS");
                  resp.setRequestHeaders(
                      HeadersResponse.newBuilder()
                          .setResponse(
                              CommonResponse.newBuilder()
                                  .setHeaderMutation(
                                      HeaderMutation.newBuilder()
                                          .addSetHeaders(
                                              io.envoyproxy.envoy.config.core.v3.HeaderValueOption
                                                  .newBuilder()
                                                  .setHeader(
                                                      io.envoyproxy.envoy.config.core.v3.HeaderValue
                                                          .newBuilder()
                                                          .setKey("req-mutated")
                                                          .setValue("true")
                                                          .build())
                                                  .build())
                                          .build())
                                  .build())
                          .build());
                } else if (request.hasRequestBody()) {
                  if (request.getRequestBody().getEndOfStream()
                      || request.getRequestBody().getEndOfStreamWithoutMessage()) {
                    receivedPhases.add("REQ_BODY_EOS");
                    resp.setRequestBody(
                        BodyResponse.newBuilder()
                            .setResponse(
                                CommonResponse.newBuilder()
                                    .setBodyMutation(
                                        BodyMutation.newBuilder()
                                            .setStreamedResponse(
                                                StreamedBodyResponse.newBuilder()
                                                    .setEndOfStream(true)
                                                    .setEndOfStreamWithoutMessage(
                                                        request.getRequestBody()
                                                            .getEndOfStreamWithoutMessage())
                                                    .build())
                                            .build())
                                    .build())
                            .build());
                  } else {
                    receivedPhases.add("REQ_BODY_MSG");
                    resp.setRequestBody(
                        BodyResponse.newBuilder()
                            .setResponse(
                                CommonResponse.newBuilder()
                                    .setBodyMutation(
                                        BodyMutation.newBuilder()
                                            .setStreamedResponse(
                                                StreamedBodyResponse.newBuilder()
                                                    .setBody(
                                                        ByteString.copyFromUtf8("MutatedBidiReq"))
                                                    .build())
                                            .build())
                                    .build())
                            .build());
                  }
                } else if (request.hasResponseHeaders()) {
                  receivedPhases.add("RESP_HEADERS");
                  resp.setResponseHeaders(HeadersResponse.newBuilder().build());
                } else if (request.hasResponseBody()) {
                  receivedPhases.add("RESP_BODY");
                  resp.setResponseBody(
                      BodyResponse.newBuilder()
                          .setResponse(
                              CommonResponse.newBuilder()
                                  .setBodyMutation(
                                      BodyMutation.newBuilder()
                                          .setStreamedResponse(
                                              StreamedBodyResponse.newBuilder()
                                                  .setBody(request.getResponseBody().getBody())
                                                  .build())
                                              .build())
                                  .build())
                          .build());
                } else if (request.hasResponseTrailers()) {
                  receivedPhases.add("RESP_TRAILERS");
                  resp.setResponseTrailers(TrailersResponse.newBuilder().build());
                  responseObserver.onNext(resp.build());
                  responseObserver.onCompleted();
                  sidecarBidiLatch.countDown();
                  return;
                }
                responseObserver.onNext(resp.build());
                sidecarBidiLatch.countDown();
              }
            });
          }

          @Override
          public void onError(Throwable t) {
          }

          @Override
          public void onCompleted() {
            responseObserver.onCompleted();
          }
        };
      }
    };
    final ExecutorService bidiTestExecutor = Executors.newFixedThreadPool(20);
    final ExecutorService sidecarExecutor = Executors.newSingleThreadExecutor();
    grpcCleanup.register(
        InProcessServerBuilder.forName(uniqueExtProcServerName)
            .addService(bidiExtProcImpl)
            .executor(sidecarExecutor)
            .build()
            .start());

    // Data Plane Server (Bidi)
    final AtomicReference<Metadata> serverReceivedHeaders = new AtomicReference<>();
    MutableHandlerRegistry uniqueBidiRegistry = new MutableHandlerRegistry();
    uniqueBidiRegistry.addService(ServerInterceptors.intercept(
        ServerServiceDefinition.builder("test.TestService")
            .addMethod(METHOD_BIDI_STREAMING, ServerCalls.asyncBidiStreamingCall(
                new ServerCalls.BidiStreamingMethod<String, String>() {
                  @Override
                  public StreamObserver<String> invoke(StreamObserver<String> responseObserver) {
                    return new StreamObserver<String>() {
                      @Override
                      public void onNext(String value) {
                        responseObserver.onNext(value + "Echo");
                      }

                      @Override
                      public void onError(Throwable t) {
                      }

                      @Override
                      public void onCompleted() {
                        responseObserver.onCompleted();
                      }
                    };
                  }
                }))
            .build(),
        new ServerInterceptor() {
          @Override
          public <ReqT, RespT> ServerCall.Listener<ReqT> interceptCall(
              ServerCall<ReqT, RespT> call, Metadata headers, ServerCallHandler<ReqT, RespT> next) {
            serverReceivedHeaders.set(headers);
            return next.startCall(call, headers);
          }
        }));
    grpcCleanup.register(
        InProcessServerBuilder.forName(uniqueDataPlaneServerName)
            .fallbackHandlerRegistry(uniqueBidiRegistry)
            .executor(bidiTestExecutor)
            .build()
            .start());

    ManagedChannel dataPlaneChannel =
        grpcCleanup.register(
            InProcessChannelBuilder.forName(uniqueDataPlaneServerName)
                .executor(bidiTestExecutor)
                .build());
    CachedChannelManager channelManager = new CachedChannelManager(config -> {
      return grpcCleanup.register(
          InProcessChannelBuilder.forName(uniqueExtProcServerName)
              .executor(bidiTestExecutor)
              .build());
    });
    ScheduledExecutorService bidiRealScheduler = Executors.newSingleThreadScheduledExecutor();
    ExternalProcessorClientInterceptor interceptor = new ExternalProcessorClientInterceptor(
        filterConfig, channelManager, bidiRealScheduler, FAKE_CONTEXT);

    final AtomicReference<String> clientReceivedBody = new AtomicReference<>();
    final CountDownLatch finishLatch = new CountDownLatch(1);
    final AtomicReference<Metadata> bidiHeadersFromInterceptor = new AtomicReference<>();

    Channel bidiInterceptingChannel =
        io.grpc.ClientInterceptors.intercept(
            dataPlaneChannel,
            new ClientInterceptor() {
              @Override
              public <ReqT, RespT> ClientCall<ReqT, RespT> interceptCall(
                  MethodDescriptor<ReqT, RespT> method, CallOptions callOptions, Channel next) {
                return new io.grpc.ForwardingClientCall.SimpleForwardingClientCall<ReqT, RespT>(
                    next.newCall(method, callOptions)) {
                  @Override
                  public void start(Listener<RespT> responseListener, Metadata headers) {
                    super.start(
                        new io.grpc.ForwardingClientCallListener
                            .SimpleForwardingClientCallListener<RespT>(responseListener) {
                          @Override
                          public void onHeaders(Metadata headers) {
                            bidiHeadersFromInterceptor.set(headers);
                            super.onHeaders(headers);
                          }
                        }, headers);
                  }
                };
              }
            });

    StreamObserver<String> bidiRequestObserver = ClientCalls.asyncBidiStreamingCall(
        interceptCall(interceptor, 
            METHOD_BIDI_STREAMING,
            DEFAULT_CALL_OPTIONS.withExecutor(bidiTestExecutor),
            bidiInterceptingChannel),
        new StreamObserver<String>() {
          @Override
          public void onNext(String value) {
            clientReceivedBody.set(value);
          }

          @Override
          public void onError(Throwable t) {
            finishLatch.countDown();
          }

          @Override
          public void onCompleted() {
            finishLatch.countDown();
          }
        });

    bidiRequestObserver.onNext("Bidi");
    bidiRequestObserver.onCompleted();

    if (!sidecarBidiLatch.await(10, TimeUnit.SECONDS)) {
      throw new AssertionError("Sidecar bidi actions failed. Received: " + receivedPhases);
    }
    assertThat(finishLatch.await(5, TimeUnit.SECONDS)).isTrue();
    
    List<String> expectedPhases =
        Arrays.asList(
            "REQ_HEADERS",
            "REQ_BODY_MSG",
            "REQ_BODY_EOS",
            "RESP_HEADERS",
            "RESP_BODY",
            "RESP_TRAILERS");
    assertThat(receivedPhases).containsExactlyElementsIn(expectedPhases).inOrder();

    assertThat(serverReceivedHeaders.get().get(reqKey)).isEqualTo("true");
    assertThat(clientReceivedBody.get()).isEqualTo("MutatedBidiReqEcho");

    bidiRealScheduler.shutdown();
    bidiSidecarResponseExecutor.shutdown();
    bidiTestExecutor.shutdown();
    sidecarExecutor.shutdown();
    channelManager.close();
  }

  // --- Category 22: Header Forwarding ---

  @Test
  public void
      givenAllowedHeaders_whenRequestHeadersForwarded_thenOnlyAllowedAreSent()
      throws Exception {
    String uniqueExtProcServerName = InProcessServerBuilder.generateName();

    final AtomicReference<io.envoyproxy.envoy.service.ext_proc.v3.HttpHeaders>
        capturedHeaders = new AtomicReference<>();
    final CountDownLatch sidecarLatch = new CountDownLatch(1);

    ExternalProcessorGrpc.ExternalProcessorImplBase extProcImpl;
    extProcImpl = new ExternalProcessorGrpc.ExternalProcessorImplBase() {
      @Override
      public StreamObserver<ProcessingRequest> process(
          final StreamObserver<ProcessingResponse> responseObserver) {
        ((ServerCallStreamObserver<ProcessingResponse>) responseObserver).request(100);
        return new StreamObserver<ProcessingRequest>() {
          @Override
          public void onNext(ProcessingRequest request) {
            if (request.hasRequestHeaders()) {
              capturedHeaders.set(request.getRequestHeaders());
              responseObserver.onNext(ProcessingResponse.newBuilder()
                  .setRequestHeaders(HeadersResponse.newBuilder().build())
                  .build());
              sidecarLatch.countDown();
            } else if (request.hasResponseHeaders()) {
              responseObserver.onNext(ProcessingResponse.newBuilder()
                  .setResponseHeaders(HeadersResponse.newBuilder().build())
                  .build());
            }
          }

          @Override
          public void onError(Throwable t) {
          }

          @Override
          public void onCompleted() {
            responseObserver.onCompleted();
          }
        };
      }
    };
    grpcCleanup.register(InProcessServerBuilder.forName(uniqueExtProcServerName)
        .addService(extProcImpl)
        .executor(Executors.newSingleThreadExecutor())
        .build().start());

    // Config with forward_rules: allowed_headers = ["x-allowed-*", "content-type"]
    ExternalProcessor proto = createBaseProto(uniqueExtProcServerName)
        .setForwardRules(HeaderForwardingRules.newBuilder()
            .setAllowedHeaders(
                io.envoyproxy.envoy.type.matcher.v3.ListStringMatcher.newBuilder()
                    .addPatterns(
                        io.envoyproxy.envoy.type.matcher.v3.StringMatcher.newBuilder()
                            .setPrefix("x-allowed-")
                            .build())
                    .addPatterns(
                        io.envoyproxy.envoy.type.matcher.v3.StringMatcher.newBuilder()
                            .setExact("content-type")
                            .build())
                    .build())
            .build())
        .build();
    ExternalProcessorFilterConfig filterConfig =
        provider.parseFilterConfig(Any.pack(proto), filterContext).config;

    CachedChannelManager channelManager = new CachedChannelManager(config -> {
      return grpcCleanup.register(
          InProcessChannelBuilder.forName(uniqueExtProcServerName)
              .executor(Executors.newSingleThreadExecutor())
              .build());
    });
    ExternalProcessorClientInterceptor interceptor = new ExternalProcessorClientInterceptor(
        filterConfig, channelManager, scheduler, FAKE_CONTEXT);

    dataPlaneServiceRegistry.addService(ServerServiceDefinition.builder("test.TestService")
        .addMethod(
            METHOD_SAY_HELLO,
            ServerCalls.asyncUnaryCall(
                (request, responseObserver) -> {
                  responseObserver.onNext("Hello");
                  responseObserver.onCompleted();
                }))
        .build());
    ManagedChannel dataPlaneChannel =
        grpcCleanup.register(
            InProcessChannelBuilder.forName(dataPlaneServerName)
                .executor(Executors.newSingleThreadExecutor())
                .build());

    Metadata headers = new Metadata();
    headers.put(
        Metadata.Key.of("x-allowed-1", Metadata.ASCII_STRING_MARSHALLER), "v1");
    headers.put(
        Metadata.Key.of("x-disallowed", Metadata.ASCII_STRING_MARSHALLER), "v2");
    headers.put(
        Metadata.Key.of("content-type", Metadata.ASCII_STRING_MARSHALLER), "application/grpc");

    final CountDownLatch appCloseLatch = new CountDownLatch(1);
    ClientCall<String, String> proxyCall =
        interceptCall(interceptor, 
            METHOD_SAY_HELLO,
            DEFAULT_CALL_OPTIONS.withExecutor(MoreExecutors.directExecutor()),
            dataPlaneChannel);
    proxyCall.start(new ClientCall.Listener<String>() {
      @Override
      public void onClose(Status status, Metadata trailers) {
        appCloseLatch.countDown();
      }
    }, headers);

    proxyCall.request(1);
    proxyCall.sendMessage("test");
    proxyCall.halfClose();

    assertThat(sidecarLatch.await(5, TimeUnit.SECONDS)).isTrue();
    assertThat(appCloseLatch.await(5, TimeUnit.SECONDS)).isTrue();
    
    List<String> headerNames = new ArrayList<>();
    for (io.envoyproxy.envoy.config.core.v3.HeaderValue hv :
        capturedHeaders.get().getHeaders().getHeadersList()) {
      headerNames.add(hv.getKey());
    }
    assertThat(headerNames).contains("x-allowed-1");
    assertThat(headerNames).contains("content-type");
    assertThat(headerNames).doesNotContain("x-disallowed");
    
    channelManager.close();
  }

  @Test
  public void
      givenAllowedHeaders_whenResponseHeadersForwarded_thenOnlyAllowedAreSent()
      throws Exception {
    String uniqueExtProcServerName = InProcessServerBuilder.generateName();

    final AtomicReference<io.envoyproxy.envoy.service.ext_proc.v3.HttpHeaders>
        capturedHeaders = new AtomicReference<>();
    final CountDownLatch sidecarLatch = new CountDownLatch(1);

    ExternalProcessorGrpc.ExternalProcessorImplBase extProcImpl;
    extProcImpl = new ExternalProcessorGrpc.ExternalProcessorImplBase() {
      @Override
      public StreamObserver<ProcessingRequest> process(
          final StreamObserver<ProcessingResponse> responseObserver) {
        ((ServerCallStreamObserver<ProcessingResponse>) responseObserver).request(100);
        return new StreamObserver<ProcessingRequest>() {
          @Override
          public void onNext(ProcessingRequest request) {
            if (request.hasRequestHeaders()) {
              responseObserver.onNext(ProcessingResponse.newBuilder()
                  .setRequestHeaders(HeadersResponse.newBuilder().build())
                  .build());
            } else if (request.hasResponseHeaders()) {
              capturedHeaders.set(request.getResponseHeaders());
              responseObserver.onNext(ProcessingResponse.newBuilder()
                  .setResponseHeaders(HeadersResponse.newBuilder().build())
                  .build());
              sidecarLatch.countDown();
            }
          }

          @Override
          public void onError(Throwable t) {
          }

          @Override
          public void onCompleted() {
            responseObserver.onCompleted();
          }
        };
      }
    };
    grpcCleanup.register(InProcessServerBuilder.forName(uniqueExtProcServerName)
        .addService(extProcImpl)
        .executor(Executors.newSingleThreadExecutor())
        .build().start());

    // Config with forward_rules: allowed_headers = ["x-allowed-*", "content-type"]
    ExternalProcessor proto = createBaseProto(uniqueExtProcServerName)
        .setProcessingMode(ProcessingMode.newBuilder()
            .setResponseHeaderMode(ProcessingMode.HeaderSendMode.SEND)
            .build())
        .setForwardRules(HeaderForwardingRules.newBuilder()
            .setAllowedHeaders(
                io.envoyproxy.envoy.type.matcher.v3.ListStringMatcher.newBuilder()
                    .addPatterns(
                        io.envoyproxy.envoy.type.matcher.v3.StringMatcher.newBuilder()
                            .setPrefix("x-allowed-")
                            .build())
                    .addPatterns(
                        io.envoyproxy.envoy.type.matcher.v3.StringMatcher.newBuilder()
                            .setExact("content-type")
                            .build())
                    .build())
            .build())
        .build();
    ExternalProcessorFilterConfig filterConfig =
        provider.parseFilterConfig(Any.pack(proto), filterContext).config;

    CachedChannelManager channelManager = new CachedChannelManager(config -> {
      return grpcCleanup.register(
          InProcessChannelBuilder.forName(uniqueExtProcServerName)
              .executor(Executors.newSingleThreadExecutor())
              .build());
    });
    ExternalProcessorClientInterceptor interceptor = new ExternalProcessorClientInterceptor(
        filterConfig, channelManager, scheduler, FAKE_CONTEXT);

    dataPlaneServiceRegistry.addService(ServerInterceptors.intercept(
        ServerServiceDefinition.builder("test.TestService")
            .addMethod(
                METHOD_SAY_HELLO,
                ServerCalls.asyncUnaryCall(
                    (request, responseObserver) -> {
                      responseObserver.onNext("Hello");
                      responseObserver.onCompleted();
                    }))
            .build(),
        new ServerInterceptor() {
          @Override
          public <ReqT, RespT> ServerCall.Listener<ReqT> interceptCall(
              ServerCall<ReqT, RespT> call, Metadata headers, ServerCallHandler<ReqT, RespT> next) {
            Metadata responseHeaders = new Metadata();
            responseHeaders.put(
                Metadata.Key.of("x-allowed-response", Metadata.ASCII_STRING_MARSHALLER), "v1");
            responseHeaders.put(
                Metadata.Key.of("x-disallowed-response", Metadata.ASCII_STRING_MARSHALLER), "v2");
            responseHeaders.put(
                Metadata.Key.of("content-type", Metadata.ASCII_STRING_MARSHALLER),
                "application/grpc");

            call.sendHeaders(responseHeaders);
            return next.startCall(call, headers);
          }
        }));
    ManagedChannel dataPlaneChannel =
        grpcCleanup.register(
            InProcessChannelBuilder.forName(dataPlaneServerName)
                .executor(Executors.newSingleThreadExecutor())
                .build());

    final CountDownLatch appCloseLatch = new CountDownLatch(1);
    ClientCall<String, String> proxyCall =
        interceptCall(interceptor, 
            METHOD_SAY_HELLO,
            DEFAULT_CALL_OPTIONS.withExecutor(MoreExecutors.directExecutor()),
            dataPlaneChannel);
    proxyCall.start(new ClientCall.Listener<String>() {
      @Override
      public void onClose(Status status, Metadata trailers) {
        appCloseLatch.countDown();
      }
    }, new Metadata());

    proxyCall.request(1);
    proxyCall.sendMessage("test");
    proxyCall.halfClose();

    assertThat(sidecarLatch.await(5, TimeUnit.SECONDS)).isTrue();
    assertThat(appCloseLatch.await(5, TimeUnit.SECONDS)).isTrue();
    
    List<String> headerNames = new ArrayList<>();
    for (io.envoyproxy.envoy.config.core.v3.HeaderValue hv :
        capturedHeaders.get().getHeaders().getHeadersList()) {
      headerNames.add(hv.getKey());
    }
    assertThat(headerNames).contains("x-allowed-response");
    assertThat(headerNames).contains("content-type");
    assertThat(headerNames).doesNotContain("x-disallowed-response");
    
    channelManager.close();
  }

  @Test
  public void givenDisallowedHeaders_whenHeadersForwarded_thenSkipped() throws Exception {
    String uniqueExtProcServerName = InProcessServerBuilder.generateName();
    String uniqueDataPlaneServerName = InProcessServerBuilder.generateName();

    final AtomicReference<io.envoyproxy.envoy.service.ext_proc.v3.HttpHeaders> capturedHeaders =
        new AtomicReference<>();
    final CountDownLatch sidecarLatch = new CountDownLatch(1);

    ExternalProcessorGrpc.ExternalProcessorImplBase extProcImpl;
    extProcImpl = new ExternalProcessorGrpc.ExternalProcessorImplBase() {
      @Override
      public StreamObserver<ProcessingRequest> process(
          final StreamObserver<ProcessingResponse> responseObserver) {
        ((ServerCallStreamObserver<ProcessingResponse>) responseObserver).request(100);
        return new StreamObserver<ProcessingRequest>() {
          @Override
          public void onNext(ProcessingRequest request) {
            if (request.hasRequestHeaders()) {
              capturedHeaders.set(request.getRequestHeaders());
              responseObserver.onNext(ProcessingResponse.newBuilder()
                  .setRequestHeaders(HeadersResponse.newBuilder().build())
                  .build());
              sidecarLatch.countDown();
            } else if (request.hasResponseHeaders()) {
              responseObserver.onNext(ProcessingResponse.newBuilder()
                  .setResponseHeaders(HeadersResponse.newBuilder().build())
                  .build());
            }
          }

          @Override
          public void onError(Throwable t) {
          }

          @Override
          public void onCompleted() {
            responseObserver.onCompleted();
          }
        };
      }
    };
    grpcCleanup.register(InProcessServerBuilder.forName(uniqueExtProcServerName)
        .addService(extProcImpl)
        .executor(Executors.newSingleThreadExecutor())
        .build().start());

    // Config with forward_rules: disallowed_headers = ["x-secret", "authorization"]
    ExternalProcessor proto = createBaseProto(uniqueExtProcServerName)
        .setForwardRules(HeaderForwardingRules.newBuilder()
            .setDisallowedHeaders(
                io.envoyproxy.envoy.type.matcher.v3.ListStringMatcher.newBuilder()
                    .addPatterns(
                        io.envoyproxy.envoy.type.matcher.v3.StringMatcher.newBuilder()
                            .setExact("x-secret")
                            .build())
                    .addPatterns(
                        io.envoyproxy.envoy.type.matcher.v3.StringMatcher.newBuilder()
                            .setExact("authorization")
                            .build())
                    .build())
            .build())
        .build();
    ExternalProcessorFilterConfig filterConfig =
        provider.parseFilterConfig(Any.pack(proto), filterContext).config;

    CachedChannelManager channelManager = new CachedChannelManager(config -> {
      return grpcCleanup.register(InProcessChannelBuilder.forName(uniqueExtProcServerName)
          .executor(Executors.newSingleThreadExecutor())
          .build());
    });
    ExternalProcessorClientInterceptor interceptor = new ExternalProcessorClientInterceptor(
        filterConfig, channelManager, scheduler, FAKE_CONTEXT);

    dataPlaneServiceRegistry.addService(ServerServiceDefinition.builder("test.TestService")
        .addMethod(METHOD_SAY_HELLO, ServerCalls.asyncUnaryCall((request, responseObserver) -> {
          responseObserver.onNext("Hello");
          responseObserver.onCompleted();
        })).build());
    ManagedChannel dataPlaneChannel =
        grpcCleanup.register(
            InProcessChannelBuilder.forName(uniqueDataPlaneServerName)
                .executor(Executors.newSingleThreadExecutor())
                .build());

    Metadata headers = new Metadata();
    headers.put(Metadata.Key.of("x-foo", Metadata.ASCII_STRING_MARSHALLER), "v1");
    headers.put(Metadata.Key.of("x-secret", Metadata.ASCII_STRING_MARSHALLER), "v2");
    headers.put(Metadata.Key.of("authorization", Metadata.ASCII_STRING_MARSHALLER), "v3");

    final CountDownLatch appCloseLatch = new CountDownLatch(1);
    ClientCall<String, String> proxyCall =
        interceptCall(interceptor, 
            METHOD_SAY_HELLO,
            DEFAULT_CALL_OPTIONS.withExecutor(MoreExecutors.directExecutor()),
            dataPlaneChannel);
    proxyCall.start(new ClientCall.Listener<String>() {
      @Override
      public void onClose(Status status, Metadata trailers) {
        appCloseLatch.countDown();
      }
    }, headers);

    proxyCall.request(1);
    proxyCall.sendMessage("test");
    proxyCall.halfClose();

    assertThat(sidecarLatch.await(5, TimeUnit.SECONDS)).isTrue();
    assertThat(appCloseLatch.await(5, TimeUnit.SECONDS)).isTrue();
    
    List<String> headerNames = new ArrayList<>();
    for (io.envoyproxy.envoy.config.core.v3.HeaderValue hv :
        capturedHeaders.get().getHeaders().getHeadersList()) {
      headerNames.add(hv.getKey());
    }
    assertThat(headerNames).contains("x-foo");
    assertThat(headerNames).doesNotContain("x-secret");
    assertThat(headerNames).doesNotContain("authorization");
    
    channelManager.close();
  }

  @Test
  public void givenBothRules_whenHeadersForwarded_thenBothAreApplied() throws Exception {
    String uniqueExtProcServerName = InProcessServerBuilder.generateName();
    String uniqueDataPlaneServerName = InProcessServerBuilder.generateName();

    final AtomicReference<io.envoyproxy.envoy.service.ext_proc.v3.HttpHeaders> capturedHeaders =
        new AtomicReference<>();
    final CountDownLatch sidecarLatch = new CountDownLatch(1);

    ExternalProcessorGrpc.ExternalProcessorImplBase extProcImpl;
    extProcImpl = new ExternalProcessorGrpc.ExternalProcessorImplBase() {
      @Override
      public StreamObserver<ProcessingRequest> process(
          final StreamObserver<ProcessingResponse> responseObserver) {
        ((ServerCallStreamObserver<ProcessingResponse>) responseObserver).request(100);
        return new StreamObserver<ProcessingRequest>() {
          @Override
          public void onNext(ProcessingRequest request) {
            if (request.hasRequestHeaders()) {
              capturedHeaders.set(request.getRequestHeaders());
              responseObserver.onNext(ProcessingResponse.newBuilder()
                  .setRequestHeaders(HeadersResponse.newBuilder().build())
                  .build());
              sidecarLatch.countDown();
            } else if (request.hasResponseHeaders()) {
              responseObserver.onNext(ProcessingResponse.newBuilder()
                  .setResponseHeaders(HeadersResponse.newBuilder().build())
                  .build());
            }
          }

          @Override
          public void onError(Throwable t) {
          }

          @Override
          public void onCompleted() {
            responseObserver.onCompleted();
          }
        };
      }
    };
    grpcCleanup.register(InProcessServerBuilder.forName(uniqueExtProcServerName)
        .addService(extProcImpl)
        .executor(Executors.newSingleThreadExecutor())
        .build().start());

    // Config with forward_rules: allowed = ["x-foo-*"], disallowed = ["x-foo-secret"]
    ExternalProcessor proto = createBaseProto(uniqueExtProcServerName)
        .setForwardRules(HeaderForwardingRules.newBuilder()
            .setAllowedHeaders(
                io.envoyproxy.envoy.type.matcher.v3.ListStringMatcher.newBuilder()
                    .addPatterns(
                        io.envoyproxy.envoy.type.matcher.v3.StringMatcher.newBuilder()
                            .setPrefix("x-foo-")
                            .build())
                    .build())
            .setDisallowedHeaders(
                io.envoyproxy.envoy.type.matcher.v3.ListStringMatcher.newBuilder()
                    .addPatterns(
                        io.envoyproxy.envoy.type.matcher.v3.StringMatcher.newBuilder()
                            .setExact("x-foo-secret")
                            .build())
                    .build())
            .build())
        .build();
    ExternalProcessorFilterConfig filterConfig =
        provider.parseFilterConfig(Any.pack(proto), filterContext).config;

    CachedChannelManager channelManager = new CachedChannelManager(config -> {
      return grpcCleanup.register(InProcessChannelBuilder.forName(uniqueExtProcServerName)
          .executor(Executors.newSingleThreadExecutor())
          .build());
    });
    ExternalProcessorClientInterceptor interceptor = new ExternalProcessorClientInterceptor(
        filterConfig, channelManager, scheduler, FAKE_CONTEXT);

    dataPlaneServiceRegistry.addService(ServerServiceDefinition.builder("test.TestService")
        .addMethod(METHOD_SAY_HELLO, ServerCalls.asyncUnaryCall((request, responseObserver) -> {
          responseObserver.onNext("Hello");
          responseObserver.onCompleted();
        })).build());
    ManagedChannel dataPlaneChannel =
        grpcCleanup.register(
            InProcessChannelBuilder.forName(uniqueDataPlaneServerName)
                .executor(Executors.newSingleThreadExecutor())
                .build());

    Metadata headers = new Metadata();
    headers.put(Metadata.Key.of("x-foo-1", Metadata.ASCII_STRING_MARSHALLER), "v1");
    headers.put(Metadata.Key.of("x-foo-secret", Metadata.ASCII_STRING_MARSHALLER), "v2");
    headers.put(Metadata.Key.of("x-bar", Metadata.ASCII_STRING_MARSHALLER), "v3");

    final CountDownLatch appCloseLatch = new CountDownLatch(1);
    ClientCall<String, String> proxyCall =
        interceptCall(interceptor, 
            METHOD_SAY_HELLO,
            DEFAULT_CALL_OPTIONS.withExecutor(MoreExecutors.directExecutor()),
            dataPlaneChannel);
    proxyCall.start(new ClientCall.Listener<String>() {
      @Override
      public void onClose(Status status, Metadata trailers) {
        appCloseLatch.countDown();
      }
    }, headers);

    proxyCall.request(1);
    proxyCall.sendMessage("test");
    proxyCall.halfClose();

    assertThat(sidecarLatch.await(5, TimeUnit.SECONDS)).isTrue();
    assertThat(appCloseLatch.await(5, TimeUnit.SECONDS)).isTrue();
    
    List<String> headerNames = new ArrayList<>();
    for (io.envoyproxy.envoy.config.core.v3.HeaderValue hv :
        capturedHeaders.get().getHeaders().getHeadersList()) {
      headerNames.add(hv.getKey());
    }
    assertThat(headerNames).contains("x-foo-1");
    assertThat(headerNames).doesNotContain("x-foo-secret");
    assertThat(headerNames).doesNotContain("x-bar");
    
    channelManager.close();
  }

  // --- Category 23: Request Attributes ---

  @Test
  public void parseFilterConfig_withUnrecognizedRequestAttribute_isIgnored() {
    ExternalProcessor proto = createBaseProto(extProcServerName)
        .addRequestAttributes("invalid.attribute")
        .build();
    ConfigOrError<ExternalProcessorFilterConfig> result =
        provider.parseFilterConfig(Any.pack(proto), filterContext);
    assertThat(result.errorDetail).isNull();
    assertThat(result.config.getRequestAttributes()).containsExactly("invalid.attribute");
  }

  @Test
  public void parseFilterConfig_withRecognizedRequestAttributes_succeeds() {
    ExternalProcessor proto = createBaseProto(extProcServerName)
        .addRequestAttributes("request.path")
        .addRequestAttributes("request.host")
        .addRequestAttributes("request.scheme") // Recognized but not set
        .build();
    ConfigOrError<ExternalProcessorFilterConfig> result =
        provider.parseFilterConfig(Any.pack(proto), filterContext);
    assertThat(result.errorDetail).isNull();
    assertThat(result.config.getRequestAttributes()).containsExactly(
        "request.path", "request.host", "request.scheme");
  }

  @Test
  public void givenRequestAttributes_whenHeaderPhase_thenAttributesSent() throws Exception {
    String uniqueExtProcServerName = InProcessServerBuilder.generateName();
    String uniqueDataPlaneServerName = InProcessServerBuilder.generateName();

    ExternalProcessor proto = createBaseProto(uniqueExtProcServerName)
        .addRequestAttributes("request.path")
        .addRequestAttributes("request.url_path")
        .addRequestAttributes("request.host")
        .addRequestAttributes("request.method")
        .addRequestAttributes("request.query")
        .build();

    final AtomicReference<ProcessingRequest> capturedRequest = new AtomicReference<>();
    final CountDownLatch sidecarLatch = new CountDownLatch(1);
    final CountDownLatch callLatch = new CountDownLatch(1);

    ExternalProcessorGrpc.ExternalProcessorImplBase extProcImpl;
    extProcImpl = new ExternalProcessorGrpc.ExternalProcessorImplBase() {
      @Override
      public StreamObserver<ProcessingRequest> process(
          final StreamObserver<ProcessingResponse> responseObserver) {
        ((ServerCallStreamObserver<ProcessingResponse>) responseObserver).request(100);
        return new StreamObserver<ProcessingRequest>() {
          @Override
          public void onNext(ProcessingRequest request) {
            if (request.hasRequestHeaders()) {
              capturedRequest.set(request);
              responseObserver.onNext(ProcessingResponse.newBuilder()
                  .setRequestHeaders(HeadersResponse.newBuilder().build())
                  .build());
              sidecarLatch.countDown();
            } else if (request.hasResponseHeaders()) {
              responseObserver.onNext(ProcessingResponse.newBuilder()
                  .setResponseHeaders(HeadersResponse.newBuilder().build())
                  .build());
            }
          }

          @Override
          public void onError(Throwable t) {
          }

          @Override
          public void onCompleted() {
            responseObserver.onCompleted();
          }
        };
      }
    };
    grpcCleanup.register(InProcessServerBuilder.forName(uniqueExtProcServerName)
        .addService(extProcImpl)
        .executor(Executors.newSingleThreadExecutor())
        .build().start());

    ExternalProcessorFilterConfig filterConfig =
        provider.parseFilterConfig(Any.pack(proto), filterContext).config;

    CachedChannelManager channelManager = new CachedChannelManager(config -> {
      return grpcCleanup.register(InProcessChannelBuilder.forName(uniqueExtProcServerName)
          .executor(Executors.newSingleThreadExecutor())
          .build());
    });
    ExternalProcessorClientInterceptor interceptor = new ExternalProcessorClientInterceptor(
        filterConfig, channelManager, scheduler, FAKE_CONTEXT);

    dataPlaneServiceRegistry.addService(ServerServiceDefinition.builder("test.TestService")
        .addMethod(METHOD_SAY_HELLO, ServerCalls.asyncUnaryCall((request, responseObserver) -> {
          responseObserver.onNext("Hello");
          responseObserver.onCompleted();
        })).build());

    ManagedChannel dataPlaneChannel = grpcCleanup.register(
        InProcessChannelBuilder.forName(uniqueDataPlaneServerName)
            .executor(Executors.newSingleThreadExecutor())
            .build());

    ClientCall<String, String> proxyCall =
        interceptCall(interceptor, 
            METHOD_SAY_HELLO,
            DEFAULT_CALL_OPTIONS.withExecutor(MoreExecutors.directExecutor()),
            dataPlaneChannel);
    
    proxyCall.start(new ClientCall.Listener<String>() {
      @Override
      public void onClose(Status status, Metadata trailers) {
        callLatch.countDown();
      }
    }, new Metadata());
    proxyCall.request(1);
    proxyCall.sendMessage("test");
    proxyCall.halfClose();

    assertThat(sidecarLatch.await(5, TimeUnit.SECONDS)).isTrue();
    assertThat(callLatch.await(5, TimeUnit.SECONDS)).isTrue();
    
    ProcessingRequest request = capturedRequest.get();
    java.util.Map<String, com.google.protobuf.Struct> attributes = request.getAttributesMap();
    assertThat(attributes.get("request.path").getFieldsOrThrow("").getStringValue())
        .isEqualTo("/test.TestService/SayHello");
    assertThat(attributes.get("request.url_path").getFieldsOrThrow("").getStringValue())
        .isEqualTo("/test.TestService/SayHello");
    assertThat(attributes.get("request.host").getFieldsOrThrow("").getStringValue())
        .isEqualTo(dataPlaneChannel.authority());
    
    channelManager.close();
  }

  @Test
  public void givenMetadataAttributes_whenHeadersPresent_thenAttributesSent() throws Exception {
    String uniqueExtProcServerName = InProcessServerBuilder.generateName();
    String uniqueDataPlaneServerName = InProcessServerBuilder.generateName();

    ExternalProcessor proto = createBaseProto(uniqueExtProcServerName)
        .addRequestAttributes("request.referer")
        .addRequestAttributes("request.useragent")
        .addRequestAttributes("request.id")
        .addRequestAttributes("request.headers")
        .build();

    final AtomicReference<ProcessingRequest> capturedRequest = new AtomicReference<>();
    final CountDownLatch sidecarLatch = new CountDownLatch(1);
    final CountDownLatch callLatch = new CountDownLatch(1);

    ExternalProcessorGrpc.ExternalProcessorImplBase extProcImpl;
    extProcImpl = new ExternalProcessorGrpc.ExternalProcessorImplBase() {
      @Override
      public StreamObserver<ProcessingRequest> process(
          final StreamObserver<ProcessingResponse> responseObserver) {
        ((ServerCallStreamObserver<ProcessingResponse>) responseObserver).request(100);
        return new StreamObserver<ProcessingRequest>() {
          @Override
          public void onNext(ProcessingRequest request) {
            if (request.hasRequestHeaders()) {
              capturedRequest.set(request);
              responseObserver.onNext(ProcessingResponse.newBuilder()
                  .setRequestHeaders(HeadersResponse.newBuilder().build())
                  .build());
              sidecarLatch.countDown();
            } else if (request.hasResponseHeaders()) {
              responseObserver.onNext(ProcessingResponse.newBuilder()
                  .setResponseHeaders(HeadersResponse.newBuilder().build())
                  .build());
            }
          }

          @Override
          public void onError(Throwable t) {
          }

          @Override
          public void onCompleted() {
            responseObserver.onCompleted();
          }
        };
      }
    };
    grpcCleanup.register(InProcessServerBuilder.forName(uniqueExtProcServerName)
        .addService(extProcImpl)
        .executor(Executors.newSingleThreadExecutor())
        .build().start());

    ExternalProcessorFilterConfig filterConfig =
        provider.parseFilterConfig(Any.pack(proto), filterContext).config;

    CachedChannelManager channelManager = new CachedChannelManager(config -> {
      return grpcCleanup.register(InProcessChannelBuilder.forName(uniqueExtProcServerName)
          .executor(Executors.newSingleThreadExecutor())
          .build());
    });
    ExternalProcessorClientInterceptor interceptor = new ExternalProcessorClientInterceptor(
        filterConfig, channelManager, scheduler, FAKE_CONTEXT);

    dataPlaneServiceRegistry.addService(ServerServiceDefinition.builder("test.TestService")
        .addMethod(METHOD_SAY_HELLO, ServerCalls.asyncUnaryCall((request, responseObserver) -> {
          responseObserver.onNext("Hello");
          responseObserver.onCompleted();
        })).build());

    ManagedChannel dataPlaneChannel = grpcCleanup.register(
        InProcessChannelBuilder.forName(uniqueDataPlaneServerName)
            .executor(Executors.newSingleThreadExecutor())
            .build());

    Metadata headers = new Metadata();
    headers.put(Metadata.Key.of("referer", Metadata.ASCII_STRING_MARSHALLER), "http://google.com");
    headers.put(Metadata.Key.of("user-agent", Metadata.ASCII_STRING_MARSHALLER), "custom-ua");
    headers.put(Metadata.Key.of("x-request-id", Metadata.ASCII_STRING_MARSHALLER), "req-123");
    headers.put(
        Metadata.Key.of("custom-header", Metadata.ASCII_STRING_MARSHALLER), "val");
    headers.put(
        Metadata.Key.of("x-bin-key-bin", Metadata.BINARY_BYTE_MARSHALLER), new byte[]{1, 2});

    ClientCall<String, String> proxyCall =
        interceptCall(interceptor, 
            METHOD_SAY_HELLO,
            DEFAULT_CALL_OPTIONS.withExecutor(Executors.newSingleThreadExecutor()),
            dataPlaneChannel);
    
    proxyCall.start(new ClientCall.Listener<String>() {
      @Override
      public void onClose(Status status, Metadata trailers) {
        callLatch.countDown();
      }
    }, headers);
    proxyCall.request(1);
    proxyCall.sendMessage("test");
    proxyCall.halfClose();

    assertThat(sidecarLatch.await(5, TimeUnit.SECONDS)).isTrue();
    assertThat(callLatch.await(5, TimeUnit.SECONDS)).isTrue();
    
    ProcessingRequest request = capturedRequest.get();
    java.util.Map<String, com.google.protobuf.Struct> attributes = request.getAttributesMap();
    assertThat(attributes.get("request.referer").getFieldsOrThrow("").getStringValue())
        .isEqualTo("http://google.com");
    assertThat(attributes.get("request.useragent").getFieldsOrThrow("").getStringValue())
        .isEqualTo("custom-ua");
    assertThat(attributes.get("request.id").getFieldsOrThrow("").getStringValue())
        .isEqualTo("req-123");
    
    com.google.protobuf.Struct headersStruct = attributes.get("request.headers");
    assertThat(headersStruct.getFieldsOrThrow("x-bin-key-bin").getStringValue())
        .isEqualTo("AQI");
    
    channelManager.close();
  }



  // --- Category 24: Response Ordering Checks ---

  @Test
  public void givenOutOfOrderReqResponses_whenMessageArrivesBeforeHeaders_thenFails()
      throws Exception {
    String uniqueExtProcServerName = InProcessServerBuilder.generateName();
    String uniqueDataPlaneServerName = InProcessServerBuilder.generateName();

    final CountDownLatch sidecarLatch = new CountDownLatch(1);
    final AtomicReference<Throwable> extProcError = new AtomicReference<>();

    ExternalProcessorGrpc.ExternalProcessorImplBase extProcImpl;
    extProcImpl = new ExternalProcessorGrpc.ExternalProcessorImplBase() {
      @Override
      public StreamObserver<ProcessingRequest> process(
          final StreamObserver<ProcessingResponse> responseObserver) {
        ((ServerCallStreamObserver<ProcessingResponse>) responseObserver).request(100);
        return new StreamObserver<ProcessingRequest>() {
          @Override
          public void onNext(ProcessingRequest request) {
            if (request.hasRequestHeaders()) {
              // Violate order: send RequestBody response before RequestHeaders response
              responseObserver.onNext(ProcessingResponse.newBuilder()
                  .setRequestBody(BodyResponse.newBuilder()
                      .setResponse(CommonResponse.newBuilder()
                          .setBodyMutation(BodyMutation.newBuilder()
                              .setStreamedResponse(StreamedBodyResponse.newBuilder()
                                  .setEndOfStream(true)
                                  .build())
                              .build())
                          .build())
                      .build())
                  .build());
              sidecarLatch.countDown();
              responseObserver.onCompleted(); // Complete stream to allow cleanup
            }
          }

          @Override
          public void onError(Throwable t) {
            extProcError.set(t);
          }

          @Override
          public void onCompleted() {
            responseObserver.onCompleted();
          }
        };
      }
    };
    grpcCleanup.register(InProcessServerBuilder.forName(uniqueExtProcServerName)
        .addService(extProcImpl)
        .executor(Executors.newSingleThreadExecutor())
        .build().start());

    ExternalProcessor proto = createBaseProto(uniqueExtProcServerName)
        .setProcessingMode(ProcessingMode.newBuilder()
            .setRequestBodyMode(ProcessingMode.BodySendMode.GRPC)
            .build())
        .build();
    ExternalProcessorFilterConfig filterConfig =
        provider.parseFilterConfig(Any.pack(proto), filterContext).config;

    CachedChannelManager channelManager = new CachedChannelManager(config -> {
      return grpcCleanup.register(InProcessChannelBuilder.forName(uniqueExtProcServerName)
          .executor(Executors.newSingleThreadExecutor())
          .build());
    });
    ExternalProcessorClientInterceptor interceptor = new ExternalProcessorClientInterceptor(
        filterConfig, channelManager, scheduler, FAKE_CONTEXT);

    dataPlaneServiceRegistry.addService(ServerServiceDefinition.builder("test.TestService")
        .addMethod(METHOD_SAY_HELLO, ServerCalls.asyncUnaryCall((request, responseObserver) -> {
          responseObserver.onNext("Hello");
          responseObserver.onCompleted();
        })).build());
    ManagedChannel dataPlaneChannel =
        grpcCleanup.register(
            InProcessChannelBuilder.forName(uniqueDataPlaneServerName)
                .executor(Executors.newSingleThreadExecutor())
                .build());

    final CountDownLatch appCloseLatch = new CountDownLatch(1);
    final AtomicReference<Status> appStatus = new AtomicReference<>();
    ClientCall<String, String> proxyCall =
        interceptCall(interceptor, 
            METHOD_SAY_HELLO,
            DEFAULT_CALL_OPTIONS.withExecutor(MoreExecutors.directExecutor()),
            dataPlaneChannel);
    proxyCall.start(new ClientCall.Listener<String>() {
      @Override public void onClose(Status status, Metadata trailers) {
        appStatus.set(status);
        appCloseLatch.countDown();
      }
    }, new Metadata());

    proxyCall.request(1);
    proxyCall.sendMessage("test");
    proxyCall.halfClose();

    assertThat(sidecarLatch.await(5, TimeUnit.SECONDS)).isTrue();
    assertThat(appCloseLatch.await(5, TimeUnit.SECONDS)).isTrue();
    
    // The call should fail with INTERNAL status
    // due to stream failure triggered by protocol error
    assertThat(appStatus.get().getCode()).isEqualTo(Status.Code.INTERNAL);
    assertThat(appStatus.get().getDescription()).contains("External processor stream failed");
    
    channelManager.close();
  }

  @Test
  public void givenUnexpectedResponseHeaders_whenHeadersArriveBeforeServerHeaders_thenFails()
      throws Exception {
    String uniqueExtProcServerName = InProcessServerBuilder.generateName();

    final CountDownLatch sidecarLatch = new CountDownLatch(1);
    final AtomicReference<Throwable> extProcError = new AtomicReference<>();

    ExternalProcessorGrpc.ExternalProcessorImplBase extProcImpl =
        new ExternalProcessorGrpc.ExternalProcessorImplBase() {
          @Override
          public StreamObserver<ProcessingRequest> process(
              final StreamObserver<ProcessingResponse> responseObserver) {
            ((ServerCallStreamObserver<ProcessingResponse>) responseObserver).request(100);
            return new StreamObserver<ProcessingRequest>() {
              @Override
              public void onNext(ProcessingRequest request) {
                if (request.hasRequestHeaders()) {
                  // Violate order: send ResponseHeaders response instead of RequestHeaders response
                  responseObserver.onNext(ProcessingResponse.newBuilder()
                      .setResponseHeaders(HeadersResponse.newBuilder().build())
                      .build());
                  sidecarLatch.countDown();
                  responseObserver.onCompleted();
                }
              }

              @Override
              public void onError(Throwable t) {
                extProcError.set(t);
              }

              @Override
              public void onCompleted() {
                responseObserver.onCompleted();
              }
            };
          }
        };

    grpcCleanup.register(InProcessServerBuilder.forName(uniqueExtProcServerName)
        .addService(extProcImpl)
        .executor(Executors.newSingleThreadExecutor())
        .build().start());

    // Configure processing mode to SEND both request and response headers
    ExternalProcessor proto = createBaseProto(uniqueExtProcServerName)
        .setProcessingMode(ProcessingMode.newBuilder()
            .setRequestHeaderMode(ProcessingMode.HeaderSendMode.SEND)
            .setResponseHeaderMode(ProcessingMode.HeaderSendMode.SEND)
            .build())
        .build();
    ConfigOrError<ExternalProcessorFilterConfig> configOrError =
        provider.parseFilterConfig(Any.pack(proto), filterContext);
    assertThat(configOrError.errorDetail).isNull();
    ExternalProcessorFilterConfig filterConfig = configOrError.config;

    CachedChannelManager channelManager = new CachedChannelManager(config -> {
      return grpcCleanup.register(InProcessChannelBuilder.forName(uniqueExtProcServerName)
          .executor(Executors.newSingleThreadExecutor())
          .build());
    });
    ExternalProcessorClientInterceptor interceptor = new ExternalProcessorClientInterceptor(
        filterConfig, channelManager, scheduler, FAKE_CONTEXT);

    dataPlaneServiceRegistry.addService(ServerServiceDefinition.builder("test.TestService")
        .addMethod(METHOD_SAY_HELLO, ServerCalls.asyncUnaryCall((request, responseObserver) -> {
          responseObserver.onNext("Hello");
          responseObserver.onCompleted();
        })).build());

    ManagedChannel dataPlaneChannel = grpcCleanup.register(
        InProcessChannelBuilder.forName(dataPlaneServerName)
            .executor(Executors.newSingleThreadExecutor())
            .build());

    final CountDownLatch appCloseLatch = new CountDownLatch(1);
    final AtomicReference<Status> appStatus = new AtomicReference<>();
    ClientCall<String, String> proxyCall = interceptCall(
        interceptor,
        METHOD_SAY_HELLO,
        DEFAULT_CALL_OPTIONS.withExecutor(MoreExecutors.directExecutor()),
        dataPlaneChannel);

    proxyCall.start(new ClientCall.Listener<String>() {
      @Override
      public void onClose(Status status, Metadata trailers) {
        appStatus.set(status);
        appCloseLatch.countDown();
      }
    }, new Metadata());

    proxyCall.request(1);
    proxyCall.sendMessage("test");
    proxyCall.halfClose();

    assertThat(sidecarLatch.await(5, TimeUnit.SECONDS)).isTrue();
    assertThat(appCloseLatch.await(5, TimeUnit.SECONDS)).isTrue();

    // The call should fail with INTERNAL status due to protocol error
    assertThat(appStatus.get().getCode()).isEqualTo(Status.Code.INTERNAL);
    assertThat(appStatus.get().getDescription()).contains("External processor stream failed");

    // The data plane call should have the local cause set to the protocol violation
    assertThat(appStatus.get().getCause()).isNotNull();
    assertThat(appStatus.get().getCause().getMessage())
        .contains("Protocol error: received response out of order");

    channelManager.close();
  }

  @Test
  public void givenUnexpectedResponseTrailers_whenTrailersArriveBeforeServerTrailers_thenFails()
      throws Exception {
    String uniqueExtProcServerName = InProcessServerBuilder.generateName();

    final CountDownLatch sidecarLatch = new CountDownLatch(1);
    final AtomicReference<Throwable> extProcError = new AtomicReference<>();

    ExternalProcessorGrpc.ExternalProcessorImplBase extProcImpl =
        new ExternalProcessorGrpc.ExternalProcessorImplBase() {
          @Override
          public StreamObserver<ProcessingRequest> process(
              final StreamObserver<ProcessingResponse> responseObserver) {
            ((ServerCallStreamObserver<ProcessingResponse>) responseObserver).request(100);
            return new StreamObserver<ProcessingRequest>() {
              @Override
              public void onNext(ProcessingRequest request) {
                if (request.hasRequestHeaders()) {
                  // Violate order: send ResponseTrailers response instead of RequestHeaders
                  responseObserver.onNext(ProcessingResponse.newBuilder()
                      .setResponseTrailers(TrailersResponse.newBuilder().build())
                      .build());
                  sidecarLatch.countDown();
                  responseObserver.onCompleted();
                }
              }

              @Override
              public void onError(Throwable t) {
                extProcError.set(t);
              }

              @Override
              public void onCompleted() {
                responseObserver.onCompleted();
              }
            };
          }
        };

    grpcCleanup.register(InProcessServerBuilder.forName(uniqueExtProcServerName)
        .addService(extProcImpl)
        .executor(Executors.newSingleThreadExecutor())
        .build().start());

    // Configure processing mode to SEND both request headers and response trailers
    ExternalProcessor proto = createBaseProto(uniqueExtProcServerName)
        .setProcessingMode(ProcessingMode.newBuilder()
            .setRequestHeaderMode(ProcessingMode.HeaderSendMode.SEND)
            .setResponseTrailerMode(ProcessingMode.HeaderSendMode.SEND)
            .build())
        .build();
    ConfigOrError<ExternalProcessorFilterConfig> configOrError =
        provider.parseFilterConfig(Any.pack(proto), filterContext);
    assertThat(configOrError.errorDetail).isNull();
    ExternalProcessorFilterConfig filterConfig = configOrError.config;

    CachedChannelManager channelManager = new CachedChannelManager(config -> {
      return grpcCleanup.register(InProcessChannelBuilder.forName(uniqueExtProcServerName)
          .executor(Executors.newSingleThreadExecutor())
          .build());
    });
    ExternalProcessorClientInterceptor interceptor = new ExternalProcessorClientInterceptor(
        filterConfig, channelManager, scheduler, FAKE_CONTEXT);

    dataPlaneServiceRegistry.addService(ServerServiceDefinition.builder("test.TestService")
        .addMethod(METHOD_SAY_HELLO, ServerCalls.asyncUnaryCall((request, responseObserver) -> {
          responseObserver.onNext("Hello");
          responseObserver.onCompleted();
        })).build());

    ManagedChannel dataPlaneChannel = grpcCleanup.register(
        InProcessChannelBuilder.forName(dataPlaneServerName)
            .executor(Executors.newSingleThreadExecutor())
            .build());

    final CountDownLatch appCloseLatch = new CountDownLatch(1);
    final AtomicReference<Status> appStatus = new AtomicReference<>();
    ClientCall<String, String> proxyCall = interceptCall(
        interceptor,
        METHOD_SAY_HELLO,
        DEFAULT_CALL_OPTIONS.withExecutor(MoreExecutors.directExecutor()),
        dataPlaneChannel);

    proxyCall.start(new ClientCall.Listener<String>() {
      @Override
      public void onClose(Status status, Metadata trailers) {
        appStatus.set(status);
        appCloseLatch.countDown();
      }
    }, new Metadata());

    proxyCall.request(1);
    proxyCall.sendMessage("test");
    proxyCall.halfClose();

    assertThat(sidecarLatch.await(5, TimeUnit.SECONDS)).isTrue();
    assertThat(appCloseLatch.await(5, TimeUnit.SECONDS)).isTrue();

    // The call should fail with INTERNAL status due to protocol error
    assertThat(appStatus.get().getCode()).isEqualTo(Status.Code.INTERNAL);
    assertThat(appStatus.get().getDescription()).contains("External processor stream failed");

    // The data plane call should have the local cause set to the protocol violation
    assertThat(appStatus.get().getCause()).isNotNull();
    assertThat(appStatus.get().getCause().getMessage())
        .contains("Protocol error: received response out of order");

    channelManager.close();
  }

  @Test
  public void givenOutOfOrderRespResponses_whenResponseBodyArrivesBeforeResponseHeaders_thenFails()
      throws Exception {
    String uniqueExtProcServerName = InProcessServerBuilder.generateName();

    final CountDownLatch sidecarLatch = new CountDownLatch(1);
    final AtomicReference<Throwable> extProcError = new AtomicReference<>();

    ExternalProcessorGrpc.ExternalProcessorImplBase extProcImpl =
        new ExternalProcessorGrpc.ExternalProcessorImplBase() {
          @Override
          public StreamObserver<ProcessingRequest> process(
              final StreamObserver<ProcessingResponse> responseObserver) {
            ((ServerCallStreamObserver<ProcessingResponse>) responseObserver).request(100);
            return new StreamObserver<ProcessingRequest>() {
              @Override
              public void onNext(ProcessingRequest request) {
                if (request.hasRequestHeaders()) {
                  // Send valid RequestHeaders response first
                  responseObserver.onNext(ProcessingResponse.newBuilder()
                      .setRequestHeaders(HeadersResponse.newBuilder().build())
                      .build());
                } else if (request.hasResponseHeaders()) {
                  // Violate order: send ResponseBody response instead of ResponseHeaders response
                  responseObserver.onNext(ProcessingResponse.newBuilder()
                      .setResponseBody(BodyResponse.newBuilder().build())
                      .build());
                  sidecarLatch.countDown();
                  responseObserver.onCompleted();
                }
              }

              @Override
              public void onError(Throwable t) {
                extProcError.set(t);
              }

              @Override
              public void onCompleted() {
                responseObserver.onCompleted();
              }
            };
          }
        };

    grpcCleanup.register(InProcessServerBuilder.forName(uniqueExtProcServerName)
        .addService(extProcImpl)
        .executor(Executors.newSingleThreadExecutor())
        .build().start());

    // Configure processing mode to SEND request headers, response headers, response body,
    // and response trailers
    ExternalProcessor proto = createBaseProto(uniqueExtProcServerName)
        .setProcessingMode(ProcessingMode.newBuilder()
            .setRequestHeaderMode(ProcessingMode.HeaderSendMode.SEND)
            .setResponseHeaderMode(ProcessingMode.HeaderSendMode.SEND)
            .setResponseBodyMode(ProcessingMode.BodySendMode.GRPC)
            .setResponseTrailerMode(ProcessingMode.HeaderSendMode.SEND)
            .build())
        .build();
    ConfigOrError<ExternalProcessorFilterConfig> configOrError =
        provider.parseFilterConfig(Any.pack(proto), filterContext);
    assertThat(configOrError.errorDetail).isNull();
    ExternalProcessorFilterConfig filterConfig = configOrError.config;

    CachedChannelManager channelManager = new CachedChannelManager(config -> {
      return grpcCleanup.register(InProcessChannelBuilder.forName(uniqueExtProcServerName)
          .executor(Executors.newSingleThreadExecutor())
          .build());
    });
    ExternalProcessorClientInterceptor interceptor = new ExternalProcessorClientInterceptor(
        filterConfig, channelManager, scheduler, FAKE_CONTEXT);

    dataPlaneServiceRegistry.addService(ServerServiceDefinition.builder("test.TestService")
        .addMethod(METHOD_SAY_HELLO, ServerCalls.asyncUnaryCall((request, responseObserver) -> {
          // The data plane server responds to trigger response headers on the client
          responseObserver.onNext("Hello");
        })).build());

    ManagedChannel dataPlaneChannel = grpcCleanup.register(
        InProcessChannelBuilder.forName(dataPlaneServerName)
            .executor(Executors.newSingleThreadExecutor())
            .build());

    final CountDownLatch appCloseLatch = new CountDownLatch(1);
    final AtomicReference<Status> appStatus = new AtomicReference<>();
    ClientCall<String, String> proxyCall = interceptCall(
        interceptor,
        METHOD_SAY_HELLO,
        DEFAULT_CALL_OPTIONS.withExecutor(MoreExecutors.directExecutor()),
        dataPlaneChannel);

    proxyCall.start(new ClientCall.Listener<String>() {
      @Override
      public void onClose(Status status, Metadata trailers) {
        appStatus.set(status);
        appCloseLatch.countDown();
      }
    }, new Metadata());

    proxyCall.request(1);
    proxyCall.sendMessage("test");
    proxyCall.halfClose();

    assertThat(sidecarLatch.await(5, TimeUnit.SECONDS)).isTrue();
    assertThat(appCloseLatch.await(5, TimeUnit.SECONDS)).isTrue();

    // The call should fail with INTERNAL status due to protocol error
    assertThat(appStatus.get().getCode()).isEqualTo(Status.Code.INTERNAL);
    assertThat(appStatus.get().getDescription()).contains("External processor stream failed");

    // The data plane call should have the local cause set to the protocol violation
    assertThat(appStatus.get().getCause()).isNotNull();
    assertThat(appStatus.get().getCause().getMessage())
        .contains("Protocol error: received response_body before headers response.");

    channelManager.close();
  }

  @Test
  public void givenValidOrder_whenResponsesArriveInOrder_thenSucceeds() throws Exception {
    String uniqueExtProcServerName = InProcessServerBuilder.generateName();

    final CountDownLatch sidecarLatch = new CountDownLatch(1);

    ExternalProcessorGrpc.ExternalProcessorImplBase extProcImpl;
    extProcImpl = new ExternalProcessorGrpc.ExternalProcessorImplBase() {
      @Override
      public StreamObserver<ProcessingRequest> process(
          final StreamObserver<ProcessingResponse> responseObserver) {
        ((ServerCallStreamObserver<ProcessingResponse>) responseObserver).request(100);
        return new StreamObserver<ProcessingRequest>() {
          @Override
          public void onNext(ProcessingRequest request) {
            if (request.hasRequestHeaders()) {
              responseObserver.onNext(ProcessingResponse.newBuilder()
                  .setRequestHeaders(HeadersResponse.newBuilder().build())
                  .build());
              sidecarLatch.countDown();
            }
          }

          @Override
          public void onError(Throwable t) {
          }

          @Override
          public void onCompleted() {
            responseObserver.onCompleted();
          }
        };
      }
    };
    grpcCleanup.register(InProcessServerBuilder.forName(uniqueExtProcServerName)
        .addService(extProcImpl)
        .executor(Executors.newSingleThreadExecutor())
        .build().start());

    // Configure processing mode to SEND request headers, but SKIP response headers
    ExternalProcessor proto = createBaseProto(uniqueExtProcServerName)
        .setProcessingMode(ProcessingMode.newBuilder()
            .setRequestHeaderMode(ProcessingMode.HeaderSendMode.SEND)
            .setResponseHeaderMode(ProcessingMode.HeaderSendMode.SKIP)
            .build())
        .build();
    ExternalProcessorFilterConfig filterConfig =
        provider.parseFilterConfig(Any.pack(proto), filterContext).config;

    CachedChannelManager channelManager = new CachedChannelManager(config -> {
      return grpcCleanup.register(InProcessChannelBuilder.forName(uniqueExtProcServerName)
          .executor(Executors.newSingleThreadExecutor())
          .build());
    });
    ExternalProcessorClientInterceptor interceptor = new ExternalProcessorClientInterceptor(
        filterConfig, channelManager, scheduler, FAKE_CONTEXT);

    dataPlaneServiceRegistry.addService(ServerServiceDefinition.builder("test.TestService")
        .addMethod(
            METHOD_SAY_HELLO,
            ServerCalls.asyncUnaryCall(
                (request, responseObserver) -> {
                  responseObserver.onNext("Hello");
                  responseObserver.onCompleted();
                }))
        .build());

    ManagedChannel dataPlaneChannel =
        grpcCleanup.register(
            InProcessChannelBuilder.forName(dataPlaneServerName)
                .executor(Executors.newSingleThreadExecutor())
                .build());

    final CountDownLatch callLatch = new CountDownLatch(1);
    final AtomicReference<Status> capturedStatus = new AtomicReference<>();

    ClientCall<String, String> proxyCall =
        interceptCall(interceptor, 
            METHOD_SAY_HELLO,
            DEFAULT_CALL_OPTIONS.withExecutor(MoreExecutors.directExecutor()),
            dataPlaneChannel);
    proxyCall.start(new ClientCall.Listener<String>() {
      @Override
      public void onClose(Status status, Metadata trailers) {
        capturedStatus.set(status);
        callLatch.countDown();
      }
    }, new Metadata());

    proxyCall.request(1);
    proxyCall.sendMessage("test");
    proxyCall.halfClose();

    // Verify that headers are processed correctly and the ordering check passes
    assertThat(sidecarLatch.await(10, TimeUnit.SECONDS)).isTrue();
    
    // Verify that the call completes successfully
    assertThat(callLatch.await(10, TimeUnit.SECONDS)).isTrue();
    assertThat(capturedStatus.get().isOk()).isTrue();
    
    channelManager.close();
  }

  @Test
  public void givenBidiStreamInterleavedEvents_whenExtProcRespondsOutOfLockstep_thenSucceeds()
      throws Exception {
    String uniqueExtProcServerName = InProcessServerBuilder.generateName();
    String uniqueDataPlaneServerName = InProcessServerBuilder.generateName();

    final CountDownLatch sidecarRequestBodyLatch = new CountDownLatch(1);
    final CountDownLatch sidecarResponseHeadersLatch = new CountDownLatch(1);
    final CountDownLatch allDoneLatch = new CountDownLatch(1);

    ExternalProcessorGrpc.ExternalProcessorImplBase extProcImpl =
        new ExternalProcessorGrpc.ExternalProcessorImplBase() {
          @Override
          public StreamObserver<ProcessingRequest> process(
              final StreamObserver<ProcessingResponse> responseObserver) {
            ((ServerCallStreamObserver<ProcessingResponse>) responseObserver).request(100);
            final AtomicReference<StreamObserver<ProcessingResponse>> observerRef =
                new AtomicReference<>(responseObserver);
            return new StreamObserver<ProcessingRequest>() {
              private ProcessingRequest savedRequestBody;

              @Override
              public void onNext(ProcessingRequest request) {
                if (request.hasRequestBody()) {
                  if (request.getRequestBody().getEndOfStream()
                      || request.getRequestBody().getEndOfStreamWithoutMessage()) {
                    // This is the half-close request!
                    observerRef.get().onNext(ProcessingResponse.newBuilder()
                        .setRequestBody(BodyResponse.newBuilder()
                            .setResponse(CommonResponse.newBuilder()
                                .setBodyMutation(BodyMutation.newBuilder()
                                    .setStreamedResponse(StreamedBodyResponse.newBuilder()
                                        .setEndOfStream(true)
                                        .build())
                                    .build())
                                .build())
                            .build())
                        .build());
                  } else {
                    savedRequestBody = request;
                    sidecarRequestBodyLatch.countDown();
                  }
                } else if (request.hasResponseHeaders()) {
                  // When RESPONSE_HEADERS is received, we respond to it first!
                  // This is out-of-lockstep because REQUEST_BODY response is still outstanding.
                  observerRef.get().onNext(ProcessingResponse.newBuilder()
                      .setResponseHeaders(HeadersResponse.newBuilder().build())
                      .build());
                  sidecarResponseHeadersLatch.countDown();

                  // Now send response to REQUEST_BODY with streamed response containing the body
                  if (savedRequestBody != null) {
                    observerRef.get().onNext(ProcessingResponse.newBuilder()
                        .setRequestBody(BodyResponse.newBuilder()
                            .setResponse(CommonResponse.newBuilder()
                                .setBodyMutation(BodyMutation.newBuilder()
                                    .setStreamedResponse(StreamedBodyResponse.newBuilder()
                                        .setBody(savedRequestBody.getRequestBody().getBody())
                                        .build())
                                    .build())
                                .build())
                            .build())
                        .build());
                  }
                }
              }

              @Override
              public void onError(Throwable t) {}

              @Override
              public void onCompleted() {
                observerRef.get().onCompleted();
              }
            };
          }
        };

    grpcCleanup.register(InProcessServerBuilder.forName(uniqueExtProcServerName)
        .addService(extProcImpl)
        .executor(scheduler)
        .build().start());

    MutableHandlerRegistry uniqueBidiRegistry = new MutableHandlerRegistry();
    uniqueBidiRegistry.addService(ServerServiceDefinition.builder("test.TestService")
        .addMethod(METHOD_BIDI_STREAMING, ServerCalls.asyncBidiStreamingCall(
            new ServerCalls.BidiStreamingMethod<String, String>() {
              @Override
              public StreamObserver<String> invoke(StreamObserver<String> responseObserver) {
                // Send headers immediately by sending a message when stream starts
                responseObserver.onNext("Welcome");
                return new StreamObserver<String>() {
                  @Override
                  public void onNext(String value) {}

                  @Override
                  public void onError(Throwable t) {}

                  @Override
                  public void onCompleted() {
                    responseObserver.onCompleted();
                  }
                };
              }
            }))
        .build());

    grpcCleanup.register(InProcessServerBuilder.forName(uniqueDataPlaneServerName)
        .fallbackHandlerRegistry(uniqueBidiRegistry)
        .executor(scheduler)
        .build().start());

    ExternalProcessor proto = createBaseProto(uniqueExtProcServerName)
        .setProcessingMode(ProcessingMode.newBuilder()
            // SKIP so data plane call starts immediately
            .setRequestHeaderMode(ProcessingMode.HeaderSendMode.SKIP)
            // GRPC body mode to trigger REQUEST_BODY
            .setRequestBodyMode(ProcessingMode.BodySendMode.GRPC)
            // SEND to trigger RESPONSE_HEADERS
            .setResponseHeaderMode(ProcessingMode.HeaderSendMode.SEND)
            .build())
        .build();
    ExternalProcessorFilterConfig filterConfig =
        provider.parseFilterConfig(Any.pack(proto), filterContext).config;

    CachedChannelManager channelManager = new CachedChannelManager(config -> {
      return grpcCleanup.register(InProcessChannelBuilder.forName(uniqueExtProcServerName)
          .executor(scheduler)
          .build());
    });

    ExternalProcessorClientInterceptor interceptor = new ExternalProcessorClientInterceptor(
        filterConfig, channelManager, scheduler, FAKE_CONTEXT);

    ManagedChannel dataPlaneChannel = grpcCleanup.register(
        InProcessChannelBuilder.forName(uniqueDataPlaneServerName)
            .executor(scheduler)
            .build());

    ClientCall<String, String> clientCall = interceptCall(interceptor,
        METHOD_BIDI_STREAMING,
        DEFAULT_CALL_OPTIONS.withExecutor(scheduler),
        dataPlaneChannel);

    StreamObserver<String> bidiRequestObserver = ClientCalls.asyncBidiStreamingCall(
        clientCall,
        new StreamObserver<String>() {
          @Override
          public void onNext(String value) {}

          @Override
          public void onError(Throwable t) {}

          @Override
          public void onCompleted() {
            allDoneLatch.countDown();
          }
        });

    // Send client message to trigger REQUEST_BODY to ext_proc
    bidiRequestObserver.onNext("ClientMsg");

    // Wait for ext_proc to process out-of-lockstep events
    while (sidecarRequestBodyLatch.getCount() > 0 || sidecarResponseHeadersLatch.getCount() > 0) {
      if (fakeClock.numPendingTasks() == 0) {
        break;
      }
      fakeClock.runDueTasks();
    }
    assertThat(sidecarRequestBodyLatch.getCount()).isEqualTo(0);
    assertThat(sidecarResponseHeadersLatch.getCount()).isEqualTo(0);

    // Complete the bidi stream
    bidiRequestObserver.onCompleted();
    while (allDoneLatch.getCount() > 0) {
      if (fakeClock.numPendingTasks() == 0) {
        break;
      }
      fakeClock.runDueTasks();
    }
    assertThat(allDoneLatch.getCount()).isEqualTo(0);

    // Clean up by cancelling the call explicitly
    clientCall.cancel("Test finished", null);

    channelManager.close();
  }

  // --- Category 25: Header Response Status Checks ---

  @Test
  public void givenRequestHeadersResponse_whenStatusIsContinueAndReplace_thenFails()
      throws Exception {
    String uniqueExtProcServerName = InProcessServerBuilder.generateName();

    final CountDownLatch sidecarLatch = new CountDownLatch(1);
    final CountDownLatch sidecarFinishedLatch = new CountDownLatch(1);

    ExternalProcessorGrpc.ExternalProcessorImplBase extProcImpl;
    extProcImpl = new ExternalProcessorGrpc.ExternalProcessorImplBase() {
      @Override
      public StreamObserver<ProcessingRequest> process(
          final StreamObserver<ProcessingResponse> responseObserver) {
        ((ServerCallStreamObserver<ProcessingResponse>) responseObserver).request(100);
        return new StreamObserver<ProcessingRequest>() {
          @Override
          public void onNext(ProcessingRequest request) {
            if (request.hasRequestHeaders()) {
              responseObserver.onNext(ProcessingResponse.newBuilder()
                  .setRequestHeaders(HeadersResponse.newBuilder()
                      .setResponse(CommonResponse.newBuilder()
                          .setStatus(CommonResponse.ResponseStatus.CONTINUE_AND_REPLACE)
                          .build())
                      .build())
                  .build());
              sidecarLatch.countDown();
              responseObserver.onCompleted();
            }
          }

          @Override
          public void onError(Throwable t) {
            sidecarFinishedLatch.countDown();
          }

          @Override
          public void onCompleted() {
            sidecarFinishedLatch.countDown();
            responseObserver.onCompleted();
          }
        };
      }
    };
    grpcCleanup.register(InProcessServerBuilder.forName(uniqueExtProcServerName)
        .addService(extProcImpl)
        .executor(Executors.newSingleThreadExecutor())
        .build().start());

    // Enable fail-open
    ExternalProcessor proto = createBaseProto(uniqueExtProcServerName)
        .setFailureModeAllow(true)
        .build();
    ExternalProcessorFilterConfig filterConfig =
        provider.parseFilterConfig(Any.pack(proto), filterContext).config;

    CachedChannelManager channelManager = new CachedChannelManager(config -> {
      return grpcCleanup.register(InProcessChannelBuilder.forName(uniqueExtProcServerName)
          .executor(Executors.newSingleThreadExecutor())
          .build());
    });
    ExternalProcessorClientInterceptor interceptor = new ExternalProcessorClientInterceptor(
        filterConfig, channelManager, scheduler, FAKE_CONTEXT);

    dataPlaneServiceRegistry.addService(ServerServiceDefinition.builder("test.TestService")
        .addMethod(METHOD_SAY_HELLO, ServerCalls.asyncUnaryCall((request, responseObserver) -> {
          responseObserver.onNext("Hello");
          responseObserver.onCompleted();
        })).build());

    ManagedChannel dataPlaneChannel = grpcCleanup.register(
        InProcessChannelBuilder.forName(dataPlaneServerName)
            .executor(Executors.newSingleThreadExecutor())
            .build());

    final CountDownLatch appCloseLatch = new CountDownLatch(1);
    final AtomicReference<Status> appStatus = new AtomicReference<>();
    ClientCall<String, String> proxyCall =
        interceptCall(interceptor, 
            METHOD_SAY_HELLO,
            DEFAULT_CALL_OPTIONS.withExecutor(MoreExecutors.directExecutor()),
            dataPlaneChannel);
    proxyCall.start(new ClientCall.Listener<String>() {
      @Override public void onClose(Status status, Metadata trailers) {
        appStatus.set(status);
        appCloseLatch.countDown();
      }
    }, new Metadata());

    proxyCall.request(1);
    proxyCall.sendMessage("test");
    try {
      proxyCall.halfClose();
    } catch (IllegalStateException ignored) {
      // ignore
    }

    assertThat(sidecarLatch.await(30, TimeUnit.SECONDS)).isTrue();
    assertThat(sidecarFinishedLatch.await(30, TimeUnit.SECONDS)).isTrue();
    assertThat(appCloseLatch.await(30, TimeUnit.SECONDS)).isTrue();

    // Call should succeed due to fail-open
    assertThat(appStatus.get().getCode()).isEqualTo(Status.Code.OK);

    channelManager.close();
  }

  @Test
  public void givenResponseHeadersResponse_whenStatusIsContinueAndReplace_thenFails()
      throws Exception {
    String uniqueExtProcServerName = InProcessServerBuilder.generateName();

    final CountDownLatch sidecarLatch = new CountDownLatch(1);
    final CountDownLatch sidecarFinishedLatch = new CountDownLatch(1);

    ExternalProcessorGrpc.ExternalProcessorImplBase extProcImpl;
    extProcImpl = new ExternalProcessorGrpc.ExternalProcessorImplBase() {
      @Override
      public StreamObserver<ProcessingRequest> process(
          final StreamObserver<ProcessingResponse> responseObserver) {
        ((ServerCallStreamObserver<ProcessingResponse>) responseObserver).request(100);
        return new StreamObserver<ProcessingRequest>() {
          @Override
          public void onNext(ProcessingRequest request) {
            if (request.hasRequestHeaders()) {
              responseObserver.onNext(ProcessingResponse.newBuilder()
                  .setRequestHeaders(HeadersResponse.newBuilder().build())
                  .build());
            } else if (request.hasResponseHeaders()) {
              responseObserver.onNext(ProcessingResponse.newBuilder()
                  .setResponseHeaders(HeadersResponse.newBuilder()
                      .setResponse(CommonResponse.newBuilder()
                          .setStatus(CommonResponse.ResponseStatus.CONTINUE_AND_REPLACE)
                          .build())
                      .build())
                  .build());
              sidecarLatch.countDown();
              responseObserver.onCompleted();
            }
          }

          @Override
          public void onError(Throwable t) {
            sidecarFinishedLatch.countDown();
          }

          @Override
          public void onCompleted() {
            sidecarFinishedLatch.countDown();
            responseObserver.onCompleted();
          }
        };
      }
    };
    grpcCleanup.register(InProcessServerBuilder.forName(uniqueExtProcServerName)
        .addService(extProcImpl)
        .executor(Executors.newSingleThreadExecutor())
        .build().start());

    // Enable response headers and fail-open
    ExternalProcessor proto = createBaseProto(uniqueExtProcServerName)
        .setFailureModeAllow(true)
        .setProcessingMode(ProcessingMode.newBuilder()
            .setResponseHeaderMode(ProcessingMode.HeaderSendMode.SEND)
            .build())
        .build();
    ExternalProcessorFilterConfig filterConfig =
        provider.parseFilterConfig(Any.pack(proto), filterContext).config;

    CachedChannelManager channelManager = new CachedChannelManager(config -> {
      return grpcCleanup.register(InProcessChannelBuilder.forName(uniqueExtProcServerName)
          .executor(Executors.newSingleThreadExecutor())
          .build());
    });
    ExternalProcessorClientInterceptor interceptor = new ExternalProcessorClientInterceptor(
        filterConfig, channelManager, scheduler, FAKE_CONTEXT);

    dataPlaneServiceRegistry.addService(ServerServiceDefinition.builder("test.TestService")
        .addMethod(METHOD_SAY_HELLO, ServerCalls.asyncUnaryCall((request, responseObserver) -> {
          responseObserver.onNext("Hello");
          responseObserver.onCompleted();
        })).build());

    ManagedChannel dataPlaneChannel = grpcCleanup.register(
        InProcessChannelBuilder.forName(dataPlaneServerName)
            .executor(Executors.newSingleThreadExecutor())
            .build());

    final CountDownLatch appCloseLatch = new CountDownLatch(1);
    final AtomicReference<Status> appStatus = new AtomicReference<>();
    ClientCall<String, String> proxyCall =
        interceptCall(interceptor, 
            METHOD_SAY_HELLO,
            DEFAULT_CALL_OPTIONS.withExecutor(MoreExecutors.directExecutor()),
            dataPlaneChannel);
    proxyCall.start(new ClientCall.Listener<String>() {
      @Override public void onClose(Status status, Metadata trailers) {
        appStatus.set(status);
        appCloseLatch.countDown();
      }
    }, new Metadata());

    proxyCall.request(1);
    proxyCall.sendMessage("test");
    try {
      proxyCall.halfClose();
    } catch (IllegalStateException ignored) {
      // ignore
    }

    assertThat(sidecarLatch.await(30, TimeUnit.SECONDS)).isTrue();
    assertThat(sidecarFinishedLatch.await(30, TimeUnit.SECONDS)).isTrue();
    assertThat(appCloseLatch.await(30, TimeUnit.SECONDS)).isTrue();

    // The call should succeed due to fail-open
    assertThat(appStatus.get().getCode()).isEqualTo(Status.Code.OK);

    channelManager.close();
  }

  @Test
  public void givenExtProcCall_whenExecutionSucceeds_thenAll4MetricsAreRecorded() throws Exception {
    final String uniqueExtProcServerName = "ext-proc-server-metrics-" + java.util.UUID.randomUUID();
    final CountDownLatch sidecarRequestHeadersLatch = new CountDownLatch(1);
    final CountDownLatch sidecarLatch = new CountDownLatch(1);

    // In-process mock server for External Processor
    ExternalProcessorGrpc.ExternalProcessorImplBase extProcImpl =
        new ExternalProcessorGrpc.ExternalProcessorImplBase() {
          @Override
          @SuppressWarnings("unchecked")
          public StreamObserver<ProcessingRequest> process(
              StreamObserver<ProcessingResponse> responseObserver) {
            ((ServerCallStreamObserver<ProcessingResponse>) responseObserver).request(100);
            return new StreamObserver<ProcessingRequest>() {
              @Override
              public void onNext(ProcessingRequest request) {
                if (request.hasRequestHeaders()) {
                  responseObserver.onNext(ProcessingResponse.newBuilder()
                      .setRequestHeaders(HeadersResponse.newBuilder().build())
                      .build());
                  sidecarRequestHeadersLatch.countDown();
                } else if (request.hasResponseHeaders()) {
                  responseObserver.onNext(ProcessingResponse.newBuilder()
                      .setResponseHeaders(HeadersResponse.newBuilder().build())
                      .build());
                  sidecarLatch.countDown();
                }
              }

              @Override
              public void onError(Throwable t) {
              }

              @Override
              public void onCompleted() {
                responseObserver.onCompleted();
              }
            };
          }
        };

    grpcCleanup.register(InProcessServerBuilder.forName(uniqueExtProcServerName)
        .addService(extProcImpl)
        .executor(Executors.newSingleThreadExecutor())
        .build().start());

    // Enable request headers and response headers
    ExternalProcessor proto = createBaseProto(uniqueExtProcServerName)
        .setProcessingMode(ProcessingMode.newBuilder()
            .setRequestHeaderMode(ProcessingMode.HeaderSendMode.SEND)
            .setResponseHeaderMode(ProcessingMode.HeaderSendMode.SEND)
            .build())
        .build();
    ExternalProcessorFilterConfig filterConfig =
        provider.parseFilterConfig(Any.pack(proto), filterContext).config;

    CachedChannelManager channelManager = new CachedChannelManager(config -> {
      return grpcCleanup.register(InProcessChannelBuilder.forName(uniqueExtProcServerName)
          .executor(Executors.newSingleThreadExecutor())
          .build());
    });

    // Mock MetricRecorder to assert records
    io.grpc.MetricRecorder mockMetricRecorder = Mockito.mock(io.grpc.MetricRecorder.class);
    Filter.FilterContext customContext = Filter.FilterContext.create(
        "envoy.ext_proc",
        mockMetricRecorder);

    ScheduledExecutorService realScheduler = Executors.newSingleThreadScheduledExecutor();
    ExternalProcessorClientInterceptor interceptor = new ExternalProcessorClientInterceptor(
        filterConfig, channelManager, realScheduler, customContext);

    final CountDownLatch dataPlaneLatch = new CountDownLatch(1);
    dataPlaneServiceRegistry.addService(ServerServiceDefinition.builder("test.TestService")
        .addMethod(METHOD_SAY_HELLO, ServerCalls.asyncUnaryCall((request, responseObserver) -> {
          new Thread(() -> {
            try {
              if (dataPlaneLatch.await(10, TimeUnit.SECONDS)) {
                responseObserver.onNext("Hello");
                responseObserver.onCompleted();
              }
            } catch (InterruptedException e) {
              responseObserver.onError(e);
            }
          }).start();
        })).build());

    ManagedChannel dataPlaneChannel = grpcCleanup.register(
        InProcessChannelBuilder.forName(dataPlaneServerName)
            .overrideAuthority("xds:///target-service-metric")
            .executor(Executors.newSingleThreadExecutor())
            .build());

    final CountDownLatch appCloseLatch = new CountDownLatch(1);
    ClientCall<String, String> proxyCall =
        interceptCall(interceptor, 
            METHOD_SAY_HELLO,
            DEFAULT_CALL_OPTIONS.withExecutor(MoreExecutors.directExecutor())
                .withOption(XdsNameResolver.CLUSTER_SELECTION_KEY, "backend-service-metric"),
            dataPlaneChannel);

    proxyCall.start(new ClientCall.Listener<String>() {
      @Override public void onClose(Status status, Metadata trailers) {
        appCloseLatch.countDown();
      }
    }, new Metadata());

    proxyCall.request(1);
    proxyCall.sendMessage("test");
    proxyCall.halfClose();

    // 1. Wait for mock Ext Proc to receive and process client request headers
    assertThat(sidecarRequestHeadersLatch.await(10, TimeUnit.SECONDS)).isTrue();

    // 2. Release the data plane server to respond back to the client call
    dataPlaneLatch.countDown();

    // 3. Assert that all stages complete in sequence deterministically
    assertThat(sidecarLatch.await(10, TimeUnit.SECONDS)).isTrue();
    assertThat(appCloseLatch.await(10, TimeUnit.SECONDS)).isTrue();

    // Clean up and close the Ext Proc stream to release in-process server/channel resources cleanly
    proxyCall.cancel("Cleanup", null);

    // Verify that the 4 duration metrics were recorded with proper labels!
    Mockito.verify(mockMetricRecorder, Mockito.times(1)).recordDoubleHistogram(
        Mockito.eq(ExternalProcessorClientInterceptor.clientHeadersDuration),
        Mockito.anyDouble(),
        Mockito.eq(com.google.common.collect.ImmutableList.of("xds:///target-service-metric")),
        Mockito.eq(com.google.common.collect.ImmutableList.of("backend-service-metric")));

    Mockito.verify(mockMetricRecorder, Mockito.times(1)).recordDoubleHistogram(
        Mockito.eq(ExternalProcessorClientInterceptor.clientHalfCloseDuration),
        Mockito.anyDouble(),
        Mockito.eq(com.google.common.collect.ImmutableList.of("xds:///target-service-metric")),
        Mockito.eq(com.google.common.collect.ImmutableList.of("backend-service-metric")));

    Mockito.verify(mockMetricRecorder, Mockito.times(1)).recordDoubleHistogram(
        Mockito.eq(ExternalProcessorClientInterceptor.serverHeadersDuration),
        Mockito.anyDouble(),
        Mockito.eq(com.google.common.collect.ImmutableList.of("xds:///target-service-metric")),
        Mockito.eq(com.google.common.collect.ImmutableList.of("backend-service-metric")));

    Mockito.verify(mockMetricRecorder, Mockito.times(1)).recordDoubleHistogram(
        Mockito.eq(ExternalProcessorClientInterceptor.serverTrailersDuration),
        Mockito.anyDouble(),
        Mockito.eq(com.google.common.collect.ImmutableList.of("xds:///target-service-metric")),
        Mockito.eq(com.google.common.collect.ImmutableList.of("backend-service-metric")));

    channelManager.close();
    realScheduler.shutdown();
  }

  @Test
  public void givenExtProcCall_whenExecutionFails_thenAll4MetricsAreRecorded() throws Exception {
    final String uniqueExtProcServerName =
        "ext-proc-server-metrics-fail-" + java.util.UUID.randomUUID();
    final CountDownLatch sidecarRequestHeadersLatch = new CountDownLatch(1);
    final CountDownLatch sidecarLatch = new CountDownLatch(1);

    // In-process mock server for External Processor
    ExternalProcessorGrpc.ExternalProcessorImplBase extProcImpl =
        new ExternalProcessorGrpc.ExternalProcessorImplBase() {
          @Override
          @SuppressWarnings("unchecked")
          public StreamObserver<ProcessingRequest> process(
              StreamObserver<ProcessingResponse> responseObserver) {
            ((ServerCallStreamObserver<ProcessingResponse>) responseObserver).request(100);
            return new StreamObserver<ProcessingRequest>() {
              @Override
              public void onNext(ProcessingRequest request) {
                if (request.hasRequestHeaders()) {
                  responseObserver.onNext(ProcessingResponse.newBuilder()
                      .setRequestHeaders(HeadersResponse.newBuilder().build())
                      .build());
                  sidecarRequestHeadersLatch.countDown();
                } else if (request.hasResponseHeaders()) {
                  responseObserver.onNext(ProcessingResponse.newBuilder()
                      .setResponseHeaders(HeadersResponse.newBuilder().build())
                      .build());
                  sidecarLatch.countDown();
                }
              }

              @Override
              public void onError(Throwable t) {
              }

              @Override
              public void onCompleted() {
                responseObserver.onCompleted();
              }
            };
          }
        };

    grpcCleanup.register(InProcessServerBuilder.forName(uniqueExtProcServerName)
        .addService(extProcImpl)
        .executor(Executors.newSingleThreadExecutor())
        .build().start());

    // Enable request headers and response headers
    ExternalProcessor proto = createBaseProto(uniqueExtProcServerName)
        .setProcessingMode(ProcessingMode.newBuilder()
            .setRequestHeaderMode(ProcessingMode.HeaderSendMode.SEND)
            .setResponseHeaderMode(ProcessingMode.HeaderSendMode.SEND)
            .build())
        .build();
    ExternalProcessorFilterConfig filterConfig =
        provider.parseFilterConfig(Any.pack(proto), filterContext).config;

    CachedChannelManager channelManager = new CachedChannelManager(config -> {
      return grpcCleanup.register(InProcessChannelBuilder.forName(uniqueExtProcServerName)
          .executor(Executors.newSingleThreadExecutor())
          .build());
    });

    // Mock MetricRecorder to assert records
    io.grpc.MetricRecorder mockMetricRecorder = Mockito.mock(io.grpc.MetricRecorder.class);
    Filter.FilterContext customContext = Filter.FilterContext.create(
        "envoy.ext_proc",
        mockMetricRecorder);

    ScheduledExecutorService realScheduler = Executors.newSingleThreadScheduledExecutor();
    ExternalProcessorClientInterceptor interceptor = new ExternalProcessorClientInterceptor(
        filterConfig, channelManager, realScheduler, customContext);

    final CountDownLatch dataPlaneLatch = new CountDownLatch(1);
    dataPlaneServiceRegistry.addService(ServerInterceptors.intercept(
        ServerServiceDefinition.builder("test.TestService")
            .addMethod(METHOD_SAY_HELLO, ServerCalls.asyncUnaryCall((request, responseObserver) -> {
              new Thread(() -> {
                try {
                  if (dataPlaneLatch.await(10, TimeUnit.SECONDS)) {
                    responseObserver.onError(
                        Status.UNAUTHENTICATED
                            .withDescription("authentication failed")
                            .asRuntimeException());
                  }
                } catch (InterruptedException e) {
                  responseObserver.onError(e);
                }
              }).start();
            })).build(),
        new ServerInterceptor() {
          @Override
          public <ReqT, RespT> ServerCall.Listener<ReqT> interceptCall(
              ServerCall<ReqT, RespT> call, Metadata headers, ServerCallHandler<ReqT, RespT> next) {
            call.sendHeaders(new Metadata());
            return next.startCall(call, headers);
          }
        }));

    ManagedChannel dataPlaneChannel = grpcCleanup.register(
        InProcessChannelBuilder.forName(dataPlaneServerName)
            .overrideAuthority("xds:///target-service-metric-fail")
            .executor(Executors.newSingleThreadExecutor())
            .build());

    final AtomicReference<Status> appStatus = new AtomicReference<>();
    final CountDownLatch appCloseLatch = new CountDownLatch(1);
    ClientCall<String, String> proxyCall =
        interceptCall(interceptor, 
            METHOD_SAY_HELLO,
            DEFAULT_CALL_OPTIONS.withExecutor(MoreExecutors.directExecutor())
                .withOption(XdsNameResolver.CLUSTER_SELECTION_KEY, "backend-service-metric-fail"),
            dataPlaneChannel);

    proxyCall.start(new ClientCall.Listener<String>() {
      @Override public void onClose(Status status, Metadata trailers) {
        appStatus.set(status);
        appCloseLatch.countDown();
      }
    }, new Metadata());

    proxyCall.request(1);
    proxyCall.sendMessage("test");
    proxyCall.halfClose();

    // 1. Wait for mock Ext Proc to receive and process client request headers
    assertThat(sidecarRequestHeadersLatch.await(10, TimeUnit.SECONDS)).isTrue();

    // 2. Release the data plane server to respond back with error
    dataPlaneLatch.countDown();

    // 3. Assert that all stages complete
    assertThat(sidecarLatch.await(10, TimeUnit.SECONDS)).isTrue();
    assertThat(appCloseLatch.await(10, TimeUnit.SECONDS)).isTrue();

    assertThat(appStatus.get().getCode()).isEqualTo(Status.Code.UNAUTHENTICATED);

    // Clean up and close the Ext Proc stream
    proxyCall.cancel("Cleanup", null);

    // Verify that the 4 duration metrics were recorded with proper labels!
    Mockito.verify(mockMetricRecorder, Mockito.times(1)).recordDoubleHistogram(
        Mockito.eq(ExternalProcessorClientInterceptor.clientHeadersDuration),
        Mockito.anyDouble(),
        Mockito.eq(com.google.common.collect.ImmutableList.of("xds:///target-service-metric-fail")),
        Mockito.eq(com.google.common.collect.ImmutableList.of("backend-service-metric-fail")));

    Mockito.verify(mockMetricRecorder, Mockito.times(1)).recordDoubleHistogram(
        Mockito.eq(ExternalProcessorClientInterceptor.clientHalfCloseDuration),
        Mockito.anyDouble(),
        Mockito.eq(com.google.common.collect.ImmutableList.of("xds:///target-service-metric-fail")),
        Mockito.eq(com.google.common.collect.ImmutableList.of("backend-service-metric-fail")));

    Mockito.verify(mockMetricRecorder, Mockito.times(1)).recordDoubleHistogram(
        Mockito.eq(ExternalProcessorClientInterceptor.serverHeadersDuration),
        Mockito.anyDouble(),
        Mockito.eq(com.google.common.collect.ImmutableList.of("xds:///target-service-metric-fail")),
        Mockito.eq(com.google.common.collect.ImmutableList.of("backend-service-metric-fail")));

    Mockito.verify(mockMetricRecorder, Mockito.times(1)).recordDoubleHistogram(
        Mockito.eq(ExternalProcessorClientInterceptor.serverTrailersDuration),
        Mockito.anyDouble(),
        Mockito.eq(com.google.common.collect.ImmutableList.of("xds:///target-service-metric-fail")),
        Mockito.eq(com.google.common.collect.ImmutableList.of("backend-service-metric-fail")));

    channelManager.close();
    realScheduler.shutdown();
  }

  // --- Category 26: Call activation with failure mode allow on and off ---
  @Test
  public void
      givenRequestHeaderModeSend_Fma_true_whenExtProcTerminates_thenCallIsActivated()
      throws Exception {
    String uniqueExtProcServerName = InProcessServerBuilder.generateName();
    String uniqueDataPlaneServerName = InProcessServerBuilder.generateName();

    ExternalProcessor proto = createBaseProto(uniqueExtProcServerName)
        .setFailureModeAllow(true)
        .build();
    ConfigOrError<ExternalProcessorFilterConfig> configOrError =
        provider.parseFilterConfig(Any.pack(proto), filterContext);
    assertThat(configOrError.errorDetail).isNull();
    ExternalProcessorFilterConfig filterConfig = configOrError.config;

    final AtomicReference<StreamObserver<ProcessingResponse>> responseObserverRef =
        new AtomicReference<>();
    final CountDownLatch streamActiveLatch = new CountDownLatch(1);

    ExternalProcessorGrpc.ExternalProcessorImplBase extProcImpl =
        new ExternalProcessorGrpc.ExternalProcessorImplBase() {
          @Override
          public StreamObserver<ProcessingRequest> process(
              StreamObserver<ProcessingResponse> responseObserver) {
            responseObserverRef.set(responseObserver);
            streamActiveLatch.countDown();
            return new StreamObserver<ProcessingRequest>() {
              @Override
              public void onNext(ProcessingRequest request) {}

              @Override
              public void onError(Throwable t) {}

              @Override
              public void onCompleted() {}
            };
          }
        };

    grpcCleanup.register(InProcessServerBuilder.forName(uniqueExtProcServerName)
        .addService(extProcImpl)
        .directExecutor()
        .build().start());

    CachedChannelManager channelManager = new CachedChannelManager(config -> {
      return grpcCleanup.register(
          InProcessChannelBuilder.forName(uniqueExtProcServerName)
              .directExecutor()
              .build());
    });

    ExternalProcessorClientInterceptor interceptor = new ExternalProcessorClientInterceptor(
        filterConfig, channelManager, scheduler, FAKE_CONTEXT);

    MutableHandlerRegistry dataPlaneRegistry = new MutableHandlerRegistry();
    grpcCleanup.register(InProcessServerBuilder.forName(uniqueDataPlaneServerName)
        .fallbackHandlerRegistry(dataPlaneRegistry)
        .directExecutor()
        .build().start());

    dataPlaneRegistry.addService(ServerServiceDefinition.builder("test.TestService")
        .addMethod(METHOD_SAY_HELLO, ServerCalls.asyncUnaryCall((request, responseObserver) -> {
          responseObserver.onNext("response");
          responseObserver.onCompleted();
        })).build());

    ManagedChannel dataPlaneChannel = grpcCleanup.register(
        InProcessChannelBuilder.forName(uniqueDataPlaneServerName)
            .directExecutor()
            .build());

    ClientCall<String, String> clientCall = interceptCall(
        interceptor, METHOD_SAY_HELLO,
        DEFAULT_CALL_OPTIONS.withExecutor(MoreExecutors.directExecutor()),
        dataPlaneChannel);

    final CountDownLatch callCompletedLatch = new CountDownLatch(1);
    final AtomicReference<Status> closedStatus = new AtomicReference<>();
    clientCall.start(new ClientCall.Listener<String>() {
      @Override
      public void onClose(Status status, Metadata trailers) {
        closedStatus.set(status);
        callCompletedLatch.countDown();
      }
    }, new Metadata());
    clientCall.request(1);

    boolean active = streamActiveLatch.await(5, TimeUnit.SECONDS);
    assertThat(active).isTrue();

    clientCall.sendMessage("app-msg");
    clientCall.halfClose();

    responseObserverRef.get().onError(new RuntimeException("Stream failure during start"));

    boolean completed = callCompletedLatch.await(5, TimeUnit.SECONDS);
    assertThat(completed).isTrue();
    // Verify call completed successfully due to FMA true (fail-open)
    assertThat(closedStatus.get().isOk()).isTrue();

    channelManager.close();
  }

  @Test
  public void
      givenRequestHeaderModeSend_Fma_false_whenExtProcTerminates_thenCallIsClosed()
      throws Exception {
    String uniqueExtProcServerName = InProcessServerBuilder.generateName();
    String uniqueDataPlaneServerName = InProcessServerBuilder.generateName();

    ExternalProcessor proto = createBaseProto(uniqueExtProcServerName)
        .setFailureModeAllow(false)
        .build();
    ConfigOrError<ExternalProcessorFilterConfig> configOrError =
        provider.parseFilterConfig(Any.pack(proto), filterContext);
    assertThat(configOrError.errorDetail).isNull();
    ExternalProcessorFilterConfig filterConfig = configOrError.config;

    final AtomicReference<StreamObserver<ProcessingResponse>> responseObserverRef =
        new AtomicReference<>();
    final CountDownLatch streamActiveLatch = new CountDownLatch(1);

    ExternalProcessorGrpc.ExternalProcessorImplBase extProcImpl =
        new ExternalProcessorGrpc.ExternalProcessorImplBase() {
          @Override
          public StreamObserver<ProcessingRequest> process(
              StreamObserver<ProcessingResponse> responseObserver) {
            responseObserverRef.set(responseObserver);
            streamActiveLatch.countDown();
            return new StreamObserver<ProcessingRequest>() {
              @Override
              public void onNext(ProcessingRequest request) {}

              @Override
              public void onError(Throwable t) {}

              @Override
              public void onCompleted() {}
            };
          }
        };

    grpcCleanup.register(InProcessServerBuilder.forName(uniqueExtProcServerName)
        .addService(extProcImpl)
        .directExecutor()
        .build().start());

    CachedChannelManager channelManager = new CachedChannelManager(config -> {
      return grpcCleanup.register(
          InProcessChannelBuilder.forName(uniqueExtProcServerName)
              .directExecutor()
              .build());
    });

    ExternalProcessorClientInterceptor interceptor = new ExternalProcessorClientInterceptor(
        filterConfig, channelManager, scheduler, FAKE_CONTEXT);

    MutableHandlerRegistry dataPlaneRegistry = new MutableHandlerRegistry();
    grpcCleanup.register(InProcessServerBuilder.forName(uniqueDataPlaneServerName)
        .fallbackHandlerRegistry(dataPlaneRegistry)
        .directExecutor()
        .build().start());

    dataPlaneRegistry.addService(ServerServiceDefinition.builder("test.TestService")
        .addMethod(METHOD_SAY_HELLO, ServerCalls.asyncUnaryCall((request, responseObserver) -> {
          responseObserver.onNext("response");
          responseObserver.onCompleted();
        })).build());

    ManagedChannel dataPlaneChannel = grpcCleanup.register(
        InProcessChannelBuilder.forName(uniqueDataPlaneServerName)
            .directExecutor()
            .build());

    ClientCall<String, String> clientCall = interceptCall(
        interceptor, METHOD_SAY_HELLO,
        DEFAULT_CALL_OPTIONS.withExecutor(MoreExecutors.directExecutor()),
        dataPlaneChannel);

    final CountDownLatch callCompletedLatch = new CountDownLatch(1);
    final AtomicReference<Status> closedStatus = new AtomicReference<>();
    clientCall.start(new ClientCall.Listener<String>() {
      @Override
      public void onClose(Status status, Metadata trailers) {
        closedStatus.set(status);
        callCompletedLatch.countDown();
      }
    }, new Metadata());
    clientCall.request(1);

    boolean active = streamActiveLatch.await(5, TimeUnit.SECONDS);
    assertThat(active).isTrue();

    // Terminate stream with error
    responseObserverRef.get().onError(new RuntimeException("Stream failure during start"));

    boolean completed = callCompletedLatch.await(5, TimeUnit.SECONDS);
    assertThat(completed).isTrue();
    // Verify call closed with INTERNAL status due to FMA false
    assertThat(closedStatus.get().getCode()).isEqualTo(Status.Code.INTERNAL);
    assertThat(closedStatus.get().getDescription()).contains("External processor stream failed");

    channelManager.close();
  }

  @Test
  public void givenFailureModeAllowTrue_whenExtProcStreamFailsAfterRequestBodySent_thenCallFails()
      throws Exception {
    String uniqueExtProcServerName = InProcessServerBuilder.generateName();
    String uniqueDataPlaneServerName = InProcessServerBuilder.generateName();

    ExternalProcessor proto = createBaseProto(uniqueExtProcServerName)
        .setFailureModeAllow(true)
        .setProcessingMode(ProcessingMode.newBuilder()
            .setRequestBodyMode(ProcessingMode.BodySendMode.GRPC)
            .build())
        .build();
    ConfigOrError<ExternalProcessorFilterConfig> configOrError =
        provider.parseFilterConfig(Any.pack(proto), filterContext);
    assertThat(configOrError.errorDetail).isNull();
    ExternalProcessorFilterConfig filterConfig = configOrError.config;

    final AtomicReference<StreamObserver<ProcessingResponse>> responseObserverRef =
        new AtomicReference<>();
    final CountDownLatch streamActiveLatch = new CountDownLatch(1);

    ExternalProcessorGrpc.ExternalProcessorImplBase extProcImpl =
        new ExternalProcessorGrpc.ExternalProcessorImplBase() {
          @Override
          public StreamObserver<ProcessingRequest> process(
              StreamObserver<ProcessingResponse> responseObserver) {
            responseObserverRef.set(responseObserver);
            streamActiveLatch.countDown();
            return new StreamObserver<ProcessingRequest>() {
              @Override
              public void onNext(ProcessingRequest request) {
                if (request.hasRequestHeaders()) {
                  responseObserver.onNext(ProcessingResponse.newBuilder()
                      .setRequestHeaders(HeadersResponse.newBuilder().build())
                      .build());
                }
              }

              @Override
              public void onError(Throwable t) {}

              @Override
              public void onCompleted() {}
            };
          }
        };

    grpcCleanup.register(InProcessServerBuilder.forName(uniqueExtProcServerName)
        .addService(extProcImpl)
        .directExecutor()
        .build().start());

    CachedChannelManager channelManager = new CachedChannelManager(config -> {
      return grpcCleanup.register(
          InProcessChannelBuilder.forName(uniqueExtProcServerName)
              .directExecutor()
              .build());
    });

    ExternalProcessorClientInterceptor interceptor = new ExternalProcessorClientInterceptor(
        filterConfig, channelManager, scheduler, FAKE_CONTEXT);

    MutableHandlerRegistry dataPlaneRegistry = new MutableHandlerRegistry();
    grpcCleanup.register(InProcessServerBuilder.forName(uniqueDataPlaneServerName)
        .fallbackHandlerRegistry(dataPlaneRegistry)
        .directExecutor()
        .build().start());

    dataPlaneRegistry.addService(ServerServiceDefinition.builder("test.TestService")
        .addMethod(METHOD_SAY_HELLO, ServerCalls.asyncUnaryCall((request, responseObserver) -> {
          responseObserver.onNext("response");
          responseObserver.onCompleted();
        })).build());

    ManagedChannel dataPlaneChannel = grpcCleanup.register(
        InProcessChannelBuilder.forName(uniqueDataPlaneServerName)
            .directExecutor()
            .build());

    ClientCall<String, String> clientCall = interceptCall(
        interceptor, METHOD_SAY_HELLO,
        DEFAULT_CALL_OPTIONS.withExecutor(MoreExecutors.directExecutor()),
        dataPlaneChannel);

    final AtomicReference<Status> closedStatus = new AtomicReference<>();
    final CountDownLatch callCompletedLatch = new CountDownLatch(1);
    clientCall.start(new ClientCall.Listener<String>() {
      @Override
      public void onClose(Status status, Metadata trailers) {
        closedStatus.set(status);
        callCompletedLatch.countDown();
      }
    }, new Metadata());
    clientCall.request(1);

    boolean active = streamActiveLatch.await(5, TimeUnit.SECONDS);
    assertThat(active).isTrue();

    clientCall.sendMessage("app-msg");
    clientCall.halfClose();

    // Now abruptly fail the stream
    responseObserverRef.get()
        .onError(new RuntimeException("Stream failure after sending body/EOS"));

    // Verify that the call failed with INTERNAL status instead of succeeding.
    boolean completed = callCompletedLatch.await(5, TimeUnit.SECONDS);
    assertThat(completed).isTrue();
    assertThat(closedStatus.get().getCode()).isEqualTo(Status.Code.INTERNAL);
    assertThat(closedStatus.get().getDescription()).contains("External processor stream failed");

    channelManager.close();
  }

  @Test
  public void givenFailureModeAllowTrue_whenExtProcStreamFailsAfterResponseBodySent_thenCallFails()
      throws Exception {
    String uniqueExtProcServerName = InProcessServerBuilder.generateName();
    String uniqueDataPlaneServerName = InProcessServerBuilder.generateName();

    ExternalProcessor proto = createBaseProto(uniqueExtProcServerName)
        .setFailureModeAllow(true)
        .setProcessingMode(ProcessingMode.newBuilder()
            .setRequestHeaderMode(ProcessingMode.HeaderSendMode.SEND)
            .setRequestBodyMode(ProcessingMode.BodySendMode.NONE)
            .setResponseHeaderMode(ProcessingMode.HeaderSendMode.SEND)
            .setResponseBodyMode(ProcessingMode.BodySendMode.GRPC)
            .setResponseTrailerMode(ProcessingMode.HeaderSendMode.SEND)
            .build())
        .build();
    ConfigOrError<ExternalProcessorFilterConfig> configOrError =
        provider.parseFilterConfig(Any.pack(proto), filterContext);
    assertThat(configOrError.errorDetail).isNull();
    ExternalProcessorFilterConfig filterConfig = configOrError.config;

    final AtomicReference<StreamObserver<ProcessingResponse>> responseObserverRef =
        new AtomicReference<>();
    final CountDownLatch streamActiveLatch = new CountDownLatch(1);
    final CountDownLatch streamFailedLatch = new CountDownLatch(1);

    ExternalProcessorGrpc.ExternalProcessorImplBase extProcImpl =
        new ExternalProcessorGrpc.ExternalProcessorImplBase() {
          @Override
          public StreamObserver<ProcessingRequest> process(
              StreamObserver<ProcessingResponse> responseObserver) {
            responseObserverRef.set(responseObserver);
            streamActiveLatch.countDown();
            return new StreamObserver<ProcessingRequest>() {
              @Override
              public void onNext(ProcessingRequest request) {
                if (request.hasRequestHeaders()) {
                  responseObserver.onNext(ProcessingResponse.newBuilder()
                      .setRequestHeaders(HeadersResponse.newBuilder().build())
                      .build());
                } else if (request.hasResponseHeaders()) {
                  responseObserver.onNext(ProcessingResponse.newBuilder()
                      .setResponseHeaders(HeadersResponse.newBuilder().build())
                      .build());
                } else if (request.hasResponseBody()) {
                  // Fail the stream once we see response body message
                  responseObserver.onError(
                      Status.INTERNAL.withDescription("Stream failure after response body")
                          .asRuntimeException());
                  streamFailedLatch.countDown();
                }
              }

              @Override
              public void onError(Throwable t) {}

              @Override
              public void onCompleted() {}
            };
          }
        };

    grpcCleanup.register(InProcessServerBuilder.forName(uniqueExtProcServerName)
        .addService(extProcImpl)
        .directExecutor()
        .build().start());

    CachedChannelManager channelManager = new CachedChannelManager(config -> {
      return grpcCleanup.register(
          InProcessChannelBuilder.forName(uniqueExtProcServerName)
              .directExecutor()
              .build());
    });

    ExternalProcessorClientInterceptor interceptor = new ExternalProcessorClientInterceptor(
        filterConfig, channelManager, scheduler, FAKE_CONTEXT);

    MutableHandlerRegistry dataPlaneRegistry = new MutableHandlerRegistry();
    grpcCleanup.register(InProcessServerBuilder.forName(uniqueDataPlaneServerName)
        .fallbackHandlerRegistry(dataPlaneRegistry)
        .directExecutor()
        .build().start());

    dataPlaneRegistry.addService(ServerServiceDefinition.builder("test.TestService")
        .addMethod(METHOD_SAY_HELLO, ServerCalls.asyncUnaryCall((request, responseObserver) -> {
          responseObserver.onNext("response-body-msg");
          responseObserver.onCompleted();
        })).build());

    ManagedChannel dataPlaneChannel = grpcCleanup.register(
        InProcessChannelBuilder.forName(uniqueDataPlaneServerName)
            .directExecutor()
            .build());

    ClientCall<String, String> clientCall = interceptCall(
        interceptor, METHOD_SAY_HELLO,
        DEFAULT_CALL_OPTIONS.withExecutor(MoreExecutors.directExecutor()),
        dataPlaneChannel);

    final AtomicReference<Status> closedStatus = new AtomicReference<>();
    final CountDownLatch callCompletedLatch = new CountDownLatch(1);
    clientCall.start(new ClientCall.Listener<String>() {
      @Override
      public void onClose(Status status, Metadata trailers) {
        closedStatus.set(status);
        callCompletedLatch.countDown();
      }
    }, new Metadata());
    clientCall.request(1);

    boolean active = streamActiveLatch.await(5, TimeUnit.SECONDS);
    assertThat(active).isTrue();

    // Since request body mode is NONE, this sendMessage is NOT sent to ext_proc
    clientCall.sendMessage("app-msg");
    clientCall.halfClose();

    // Verify call completed and failed with INTERNAL status
    boolean completed = callCompletedLatch.await(5, TimeUnit.SECONDS);
    assertThat(completed).isTrue();
    assertThat(closedStatus.get().getCode()).isEqualTo(Status.Code.INTERNAL);
    assertThat(closedStatus.get().getDescription()).contains("External processor stream failed");

    channelManager.close();
  }

  @Test
  public void givenObservabilityTrue_whenExtProcStreamFails_thenCallContinues()
      throws Exception {
    String uniqueExtProcServerName = InProcessServerBuilder.generateName();

    ExternalProcessor proto = createBaseProto(uniqueExtProcServerName)
        .setFailureModeAllow(false)
        .setObservabilityMode(true)
        .build();
    ConfigOrError<ExternalProcessorFilterConfig> configOrError =
        provider.parseFilterConfig(Any.pack(proto), filterContext);
    assertThat(configOrError.errorDetail).isNull();
    ExternalProcessorFilterConfig filterConfig = configOrError.config;

    final CountDownLatch streamActiveLatch = new CountDownLatch(1);

    ExternalProcessorGrpc.ExternalProcessorImplBase extProcImpl =
        new ExternalProcessorGrpc.ExternalProcessorImplBase() {
          @Override
          public StreamObserver<ProcessingRequest> process(
              StreamObserver<ProcessingResponse> responseObserver) {
            streamActiveLatch.countDown();
            return new StreamObserver<ProcessingRequest>() {
              @Override
              public void onNext(ProcessingRequest request) {
                if (request.hasRequestHeaders()) {
                  // Fail the stream immediately on receiving headers
                  responseObserver.onError(
                      Status.INTERNAL.withDescription("Simulated sidecar failure")
                          .asRuntimeException());
                }
              }

              @Override
              public void onError(Throwable t) {}

              @Override
              public void onCompleted() {}
            };
          }
        };

    grpcCleanup.register(InProcessServerBuilder.forName(uniqueExtProcServerName)
        .addService(extProcImpl)
        .directExecutor()
        .build().start());

    CachedChannelManager channelManager = new CachedChannelManager(config -> {
      return grpcCleanup.register(
          InProcessChannelBuilder.forName(uniqueExtProcServerName)
              .directExecutor()
              .build());
    });

    ExternalProcessorClientInterceptor interceptor = new ExternalProcessorClientInterceptor(
        filterConfig, channelManager, scheduler, FAKE_CONTEXT);

    final CountDownLatch dataPlaneLatch = new CountDownLatch(1);
    dataPlaneServiceRegistry.addService(ServerServiceDefinition.builder("test.TestService")
        .addMethod(METHOD_SAY_HELLO, ServerCalls.asyncUnaryCall(
            (request, responseObserver) -> {
              responseObserver.onNext("Hello " + request);
              responseObserver.onCompleted();
              dataPlaneLatch.countDown();
            }))
        .build());

    ManagedChannel dataPlaneChannel = grpcCleanup.register(
        InProcessChannelBuilder.forName(dataPlaneServerName).directExecutor().build());

    final CountDownLatch closedLatch = new CountDownLatch(1);
    final AtomicReference<Status> closedStatus = new AtomicReference<>();
    ClientCall.Listener<String> appListener = new ClientCall.Listener<String>() {
      @Override
      public void onClose(Status status, Metadata trailers) {
        closedStatus.set(status);
        closedLatch.countDown();
      }
    };

    CallOptions callOptions = DEFAULT_CALL_OPTIONS.withExecutor(MoreExecutors.directExecutor());
    ClientCall<String, String> proxyCall =
        interceptCall(interceptor, METHOD_SAY_HELLO, callOptions, dataPlaneChannel);
    proxyCall.start(appListener, new Metadata());

    proxyCall.request(1);
    proxyCall.sendMessage("test");
    proxyCall.halfClose();

    // Verify stream failed
    assertThat(streamActiveLatch.await(5, TimeUnit.SECONDS)).isTrue();

    // Verify data plane call still succeeded (observability mode ignores ext_proc failure)
    assertThat(dataPlaneLatch.await(5, TimeUnit.SECONDS)).isTrue();
    assertThat(closedLatch.await(5, TimeUnit.SECONDS)).isTrue();
    assertThat(closedStatus.get().isOk()).isTrue();

    proxyCall.cancel("Cleanup", null);
    channelManager.close();
  }

  // --- Category 27: Request-Scoped Context Propagation ---

  @Test
  public void clientInterceptor_contextPropagatedToStartCall() throws Exception {
    String uniqueExtProcServerName = InProcessServerBuilder.generateName();
    ExternalProcessorGrpc.ExternalProcessorImplBase extProcImpl = 
        new ExternalProcessorGrpc.ExternalProcessorImplBase() {
          @Override
          public StreamObserver<ProcessingRequest> process(
              StreamObserver<ProcessingResponse> responseObserver) {
            return new StreamObserver<ProcessingRequest>() {
              @Override
              public void onNext(ProcessingRequest request) {
                if (request.hasRequestHeaders()) {
                  responseObserver.onNext(ProcessingResponse.newBuilder()
                      .setRequestHeaders(HeadersResponse.newBuilder().build())
                      .build());
                } else if (request.hasResponseHeaders()) {
                  responseObserver.onNext(ProcessingResponse.newBuilder()
                      .setResponseHeaders(HeadersResponse.newBuilder().build())
                      .build());
                }
              }

              @Override
              public void onError(Throwable t) {}

              @Override
              public void onCompleted() {
                responseObserver.onCompleted();
              }
            };
          }
        };

    ExecutorService extProcServerExecutor = Executors.newSingleThreadExecutor();
    grpcCleanup.register(InProcessServerBuilder.forName(uniqueExtProcServerName)
        .addService(extProcImpl)
        .executor(extProcServerExecutor)
        .build().start());

    ExternalProcessor proto = createBaseProto(uniqueExtProcServerName)
        .setProcessingMode(ProcessingMode.newBuilder()
            .setRequestHeaderMode(ProcessingMode.HeaderSendMode.SEND)
            .build())
        .build();
    ExternalProcessorFilterConfig filterConfig =
        provider.parseFilterConfig(Any.pack(proto), filterContext).config;

    ExecutorService extProcChannelExecutor = Executors.newSingleThreadExecutor();
    CachedChannelManager channelManager = new CachedChannelManager(config -> {
      return grpcCleanup.register(InProcessChannelBuilder.forName(uniqueExtProcServerName)
          .executor(extProcChannelExecutor)
          .build());
    });

    ExternalProcessorClientInterceptor interceptor = new ExternalProcessorClientInterceptor(
        filterConfig, channelManager, scheduler, FAKE_CONTEXT);

    final Context.Key<String> testKey = Context.key("test-key");
    Context testContext = Context.current().withValue(testKey, "test-value");
    final AtomicReference<String> contextValueAtDownstreamStart = new AtomicReference<>();
    final CountDownLatch downstreamStartLatch = new CountDownLatch(1);

    ClientInterceptor assertInterceptor = new ClientInterceptor() {
      @Override
      public <ReqT, RespT> ClientCall<ReqT, RespT> interceptCall(
          MethodDescriptor<ReqT, RespT> method, CallOptions callOptions, Channel next) {
        return new SimpleForwardingClientCall<ReqT, RespT>(next.newCall(method, callOptions)) {
          @Override
          public void start(ClientCall.Listener<RespT> responseListener, Metadata headers) {
            contextValueAtDownstreamStart.set(testKey.get());
            super.start(responseListener, headers);
            downstreamStartLatch.countDown();
          }
        };
      }
    };

    dataPlaneServiceRegistry.addService(ServerServiceDefinition.builder("test.TestService")
        .addMethod(METHOD_SAY_HELLO, ServerCalls.asyncUnaryCall((request, responseObserver) -> {
          responseObserver.onNext("response-msg");
          responseObserver.onCompleted();
        })).build());

    ExecutorService dataPlaneChannelExecutor = Executors.newSingleThreadExecutor();
    ManagedChannel dataPlaneChannel = grpcCleanup.register(
        InProcessChannelBuilder.forName(dataPlaneServerName)
            .intercept(assertInterceptor)
            .executor(dataPlaneChannelExecutor)
            .build());

    final AtomicReference<ClientCall<String, String>> proxyCallRef = new AtomicReference<>();
    ExecutorService callExecutor = Executors.newSingleThreadExecutor();
    try {
      testContext.run(() -> {
        ClientCall<String, String> proxyCall = interceptCall(
            interceptor,
            METHOD_SAY_HELLO,
            DEFAULT_CALL_OPTIONS.withExecutor(callExecutor),
            dataPlaneChannel);
        proxyCallRef.set(proxyCall);
        proxyCall.start(new ClientCall.Listener<String>() {}, new Metadata());
      });

      ClientCall<String, String> proxyCall = proxyCallRef.get();

      proxyCall.request(1);
      proxyCall.sendMessage("hello");
      proxyCall.halfClose();

      assertThat(downstreamStartLatch.await(5, TimeUnit.SECONDS)).isTrue();
      assertThat(contextValueAtDownstreamStart.get()).isEqualTo("test-value");

      proxyCall.cancel("cleanup", null);
    } finally {
      channelManager.close();
      shutdownAndAwaitTermination(extProcServerExecutor);
      shutdownAndAwaitTermination(extProcChannelExecutor);
      shutdownAndAwaitTermination(dataPlaneChannelExecutor);
      shutdownAndAwaitTermination(callExecutor);
    }
  }

  @Test
  public void clientInterceptor_contextPropagatedToListenerCallbacks() throws Exception {
    String uniqueExtProcServerName = InProcessServerBuilder.generateName();
    ExternalProcessorGrpc.ExternalProcessorImplBase extProcImpl = 
        new ExternalProcessorGrpc.ExternalProcessorImplBase() {
          @Override
          public StreamObserver<ProcessingRequest> process(
              StreamObserver<ProcessingResponse> responseObserver) {
            return new StreamObserver<ProcessingRequest>() {
              @Override
              public void onNext(ProcessingRequest request) {
                if (request.hasRequestHeaders()) {
                  responseObserver.onNext(ProcessingResponse.newBuilder()
                      .setRequestHeaders(HeadersResponse.newBuilder().build())
                      .build());
                } else if (request.hasResponseHeaders()) {
                  responseObserver.onNext(ProcessingResponse.newBuilder()
                      .setResponseHeaders(HeadersResponse.newBuilder().build())
                      .build());
                }
              }

              @Override
              public void onError(Throwable t) {}

              @Override
              public void onCompleted() {
                responseObserver.onCompleted();
              }
            };
          }
        };

    ExecutorService extProcServerExecutor = Executors.newSingleThreadExecutor();
    grpcCleanup.register(InProcessServerBuilder.forName(uniqueExtProcServerName)
        .addService(extProcImpl)
        .executor(extProcServerExecutor)
        .build().start());

    ExternalProcessor proto = createBaseProto(uniqueExtProcServerName)
        .setProcessingMode(ProcessingMode.newBuilder()
            .setRequestHeaderMode(ProcessingMode.HeaderSendMode.SEND)
            .setResponseHeaderMode(ProcessingMode.HeaderSendMode.SEND)
            .build())
        .build();
    ExternalProcessorFilterConfig filterConfig =
        provider.parseFilterConfig(Any.pack(proto), filterContext).config;

    ExecutorService extProcChannelExecutor = Executors.newSingleThreadExecutor();
    CachedChannelManager channelManager = new CachedChannelManager(config -> {
      return grpcCleanup.register(InProcessChannelBuilder.forName(uniqueExtProcServerName)
          .executor(extProcChannelExecutor)
          .build());
    });

    ExternalProcessorClientInterceptor interceptor = new ExternalProcessorClientInterceptor(
        filterConfig, channelManager, scheduler, FAKE_CONTEXT);

    dataPlaneServiceRegistry.addService(ServerServiceDefinition.builder("test.TestService")
        .addMethod(METHOD_SAY_HELLO, ServerCalls.asyncUnaryCall((request, responseObserver) -> {
          responseObserver.onNext("response-msg");
          responseObserver.onCompleted();
        })).build());

    ExecutorService dataPlaneChannelExecutor = Executors.newSingleThreadExecutor();
    ManagedChannel dataPlaneChannel = grpcCleanup.register(
        InProcessChannelBuilder.forName(dataPlaneServerName)
            .executor(dataPlaneChannelExecutor)
            .build());

    final Context.Key<String> testKey = Context.key("test-key");
    Context testContext = Context.current().withValue(testKey, "test-value");

    final AtomicReference<String> onHeadersContext = new AtomicReference<>();
    final AtomicReference<String> onMessageContext = new AtomicReference<>();
    final AtomicReference<String> onCloseContext = new AtomicReference<>();
    final AtomicReference<String> onReadyContext = new AtomicReference<>();
    final CountDownLatch latch = new CountDownLatch(1);

    ClientCall.Listener<String> appListener = new ClientCall.Listener<String>() {
      @Override
      public void onHeaders(Metadata headers) {
        onHeadersContext.set(testKey.get());
      }

      @Override
      public void onMessage(String message) {
        onMessageContext.set(testKey.get());
      }

      @Override
      public void onClose(Status status, Metadata trailers) {
        onCloseContext.set(testKey.get());
        latch.countDown();
      }

      @Override
      public void onReady() {
        onReadyContext.set(testKey.get());
      }
    };

    final AtomicReference<ClientCall<String, String>> proxyCallRef = new AtomicReference<>();
    ExecutorService callExecutor = Executors.newSingleThreadExecutor();
    try {
      testContext.run(() -> {
        ClientCall<String, String> proxyCall = interceptCall(
            interceptor,
            METHOD_SAY_HELLO,
            DEFAULT_CALL_OPTIONS.withExecutor(callExecutor),
            dataPlaneChannel);
        proxyCallRef.set(proxyCall);
        proxyCall.start(appListener, new Metadata());
      });

      ClientCall<String, String> proxyCall = proxyCallRef.get();

      proxyCall.request(1);
      proxyCall.sendMessage("hello");
      proxyCall.halfClose();

      assertThat(latch.await(5, TimeUnit.SECONDS)).isTrue();

      assertThat(onHeadersContext.get()).isEqualTo("test-value");
      assertThat(onMessageContext.get()).isEqualTo("test-value");
      assertThat(onCloseContext.get()).isEqualTo("test-value");
      assertThat(onReadyContext.get()).isEqualTo("test-value");

      proxyCall.cancel("cleanup", null);
    } finally {
      channelManager.close();
      shutdownAndAwaitTermination(extProcServerExecutor);
      shutdownAndAwaitTermination(extProcChannelExecutor);
      shutdownAndAwaitTermination(dataPlaneChannelExecutor);
      shutdownAndAwaitTermination(callExecutor);
    }
  }

  @Test
  public void clientInterceptor_contextPropagatedToExtProcStub() throws Exception {
    String uniqueExtProcServerName = InProcessServerBuilder.generateName();
    ExternalProcessorGrpc.ExternalProcessorImplBase extProcImpl = 
        new ExternalProcessorGrpc.ExternalProcessorImplBase() {
          @Override
          public StreamObserver<ProcessingRequest> process(
              StreamObserver<ProcessingResponse> responseObserver) {
            return new StreamObserver<ProcessingRequest>() {
              @Override
              public void onNext(ProcessingRequest request) {}

              @Override
              public void onError(Throwable t) {}

              @Override
              public void onCompleted() {}
            };
          }
        };

    ExecutorService extProcServerExecutor = Executors.newSingleThreadExecutor();
    grpcCleanup.register(InProcessServerBuilder.forName(uniqueExtProcServerName)
        .addService(extProcImpl)
        .executor(extProcServerExecutor)
        .build().start());

    ExternalProcessor proto = createBaseProto(uniqueExtProcServerName).build();
    ExternalProcessorFilterConfig filterConfig =
        provider.parseFilterConfig(Any.pack(proto), filterContext).config;

    final Context.Key<String> testKey = Context.key("test-key");
    Context testContext = Context.current().withValue(testKey, "test-value");
    final AtomicReference<String> contextAtExtProcCall = new AtomicReference<>();
    final CountDownLatch extProcCallLatch = new CountDownLatch(1);

    ExecutorService extProcChannelExecutor = Executors.newSingleThreadExecutor();
    CachedChannelManager channelManager = new CachedChannelManager(config -> {
      return grpcCleanup.register(InProcessChannelBuilder.forName(uniqueExtProcServerName)
          .intercept(new ClientInterceptor() {
            @Override
            public <ReqT, RespT> ClientCall<ReqT, RespT> interceptCall(
                MethodDescriptor<ReqT, RespT> method, CallOptions callOptions, Channel next) {
              if (method.equals(ExternalProcessorGrpc.getProcessMethod())) {
                contextAtExtProcCall.set(testKey.get());
                extProcCallLatch.countDown();
              }
              return next.newCall(method, callOptions);
            }
          })
          .executor(extProcChannelExecutor)
          .build());
    });

    ExternalProcessorClientInterceptor interceptor = new ExternalProcessorClientInterceptor(
        filterConfig, channelManager, scheduler, FAKE_CONTEXT);

    ExecutorService dataPlaneChannelExecutor = Executors.newSingleThreadExecutor();
    ManagedChannel dataPlaneChannel = grpcCleanup.register(
        InProcessChannelBuilder.forName(dataPlaneServerName)
            .executor(dataPlaneChannelExecutor)
            .build());

    final AtomicReference<ClientCall<String, String>> proxyCallRef = new AtomicReference<>();
    ExecutorService callExecutor = Executors.newSingleThreadExecutor();
    try {
      testContext.run(() -> {
        ClientCall<String, String> proxyCall = interceptCall(
            interceptor,
            METHOD_SAY_HELLO,
            DEFAULT_CALL_OPTIONS.withExecutor(callExecutor),
            dataPlaneChannel);
        proxyCallRef.set(proxyCall);
        proxyCall.start(new ClientCall.Listener<String>() {}, new Metadata());
      });

      ClientCall<String, String> proxyCall = proxyCallRef.get();

      assertThat(extProcCallLatch.await(5, TimeUnit.SECONDS)).isTrue();
      assertThat(contextAtExtProcCall.get()).isEqualTo("test-value");

      proxyCall.cancel("cleanup", null);
    } finally {
      channelManager.close();
      shutdownAndAwaitTermination(extProcServerExecutor);
      shutdownAndAwaitTermination(extProcChannelExecutor);
      shutdownAndAwaitTermination(dataPlaneChannelExecutor);
      shutdownAndAwaitTermination(callExecutor);
    }
  }

  // --- Category 28: Header Option Value Spec Compliance and Validation ---

  @Test
  @SuppressWarnings("unchecked")
  public void serialization_specCompliance() throws Exception {
    String uniqueExtProcServerName = InProcessServerBuilder.generateName();
    ExternalProcessor proto = ExternalProcessor.newBuilder()
        .setGrpcService(GrpcService.newBuilder()
            .setGoogleGrpc(GrpcService.GoogleGrpc.newBuilder()
                .setTargetUri("in-process:///" + uniqueExtProcServerName)
                .addChannelCredentialsPlugin(Any.newBuilder()
                    .setTypeUrl(
                        "type.googleapis.com/envoy.extensions.grpc_service."
                            + "channel_credentials.insecure.v3.InsecureCredentials")
                    .build())
                .build())
            .build())
        .setProcessingMode(ProcessingMode.newBuilder()
            .setRequestHeaderMode(ProcessingMode.HeaderSendMode.SEND).build())
        .build();
    ExternalProcessorFilterConfig filterConfig =
        provider.parseFilterConfig(Any.pack(proto), filterContext).config;

    final CountDownLatch requestSentLatch = new CountDownLatch(1);
    final AtomicReference<ProcessingRequest> capturedRequest = new AtomicReference<>();
    ExternalProcessorGrpc.ExternalProcessorImplBase extProcImpl =
        new ExternalProcessorGrpc.ExternalProcessorImplBase() {
          @Override
          public StreamObserver<ProcessingRequest> process(
              StreamObserver<ProcessingResponse> responseObserver) {
            ((ServerCallStreamObserver<ProcessingResponse>) responseObserver).request(100);
            return new StreamObserver<ProcessingRequest>() {
              @Override
              public void onNext(ProcessingRequest request) {
                capturedRequest.set(request);
                requestSentLatch.countDown();
              }

              @Override
              public void onError(Throwable t) {}

              @Override
              public void onCompleted() {
                responseObserver.onCompleted();
              }
            };
          }
        };
    grpcCleanup.register(InProcessServerBuilder.forName(uniqueExtProcServerName)
        .addService(extProcImpl)
        .directExecutor()
        .build().start());

    CachedChannelManager channelManager = new CachedChannelManager(config -> {
      return grpcCleanup.register(
          InProcessChannelBuilder.forName(uniqueExtProcServerName).directExecutor().build());
    });

    ExternalProcessorClientInterceptor interceptor = new ExternalProcessorClientInterceptor(
        filterConfig, channelManager, scheduler, FAKE_CONTEXT);

    ManagedChannel dataPlaneChannel =
        grpcCleanup.register(
            InProcessChannelBuilder.forName(dataPlaneServerName).directExecutor().build());

    CallOptions callOptions = DEFAULT_CALL_OPTIONS.withExecutor(MoreExecutors.directExecutor());
    ClientCall<String, String> proxyCall =
        interceptCall(interceptor, METHOD_SAY_HELLO, callOptions, dataPlaneChannel);

    Metadata headers = new Metadata();
    headers.put(Metadata.Key.of("custom-ascii", Metadata.ASCII_STRING_MARSHALLER), "hello-world");
    headers.put(
        Metadata.Key.of("custom-bin", Metadata.BINARY_BYTE_MARSHALLER),
        new byte[]{0x00, 0x01, 0x02});

    proxyCall.start(new ClientCall.Listener<String>() {}, headers);

    assertThat(requestSentLatch.await(5, TimeUnit.SECONDS)).isTrue();
    ProcessingRequest req = capturedRequest.get();
    assertThat(req.hasRequestHeaders()).isTrue();
    
    // Find our headers in the captured request
    io.envoyproxy.envoy.config.core.v3.HeaderMap headerMap = req.getRequestHeaders().getHeaders();
    io.envoyproxy.envoy.config.core.v3.HeaderValue customAsciiProto = null;
    io.envoyproxy.envoy.config.core.v3.HeaderValue customBinProto = null;
    for (io.envoyproxy.envoy.config.core.v3.HeaderValue hv : headerMap.getHeadersList()) {
      if (hv.getKey().equals("custom-ascii")) {
        customAsciiProto = hv;
      } else if (hv.getKey().equals("custom-bin")) {
        customBinProto = hv;
      }
    }

    assertThat(customAsciiProto).isNotNull();
    // ASCII: value is not set, raw_value is set to the ASCII string bytes
    assertThat(customAsciiProto.getValue()).isEmpty();
    assertThat(customAsciiProto.getRawValue().toStringUtf8()).isEqualTo("hello-world");

    assertThat(customBinProto).isNotNull();
    // Binary: value is not set, raw_value is set to base64-encoded bytes
    assertThat(customBinProto.getValue()).isEmpty();
    String expectedBase64 = BaseEncoding.base64().encode(new byte[]{0x00, 0x01, 0x02});
    assertThat(customBinProto.getRawValue().toStringUtf8()).isEqualTo(expectedBase64);

    proxyCall.cancel("Cleanup", null);
    channelManager.close();
  }

  @Test
  @SuppressWarnings("unchecked")
  public void deserialization_preferRawValue() throws Exception {
    String uniqueExtProcServerName = InProcessServerBuilder.generateName();
    String uniqueDataPlaneServerName = InProcessServerBuilder.generateName();
    ExternalProcessor proto = ExternalProcessor.newBuilder()
        .setGrpcService(GrpcService.newBuilder()
            .setGoogleGrpc(GrpcService.GoogleGrpc.newBuilder()
                .setTargetUri("in-process:///" + uniqueExtProcServerName)
                .addChannelCredentialsPlugin(Any.newBuilder()
                    .setTypeUrl(
                        "type.googleapis.com/envoy.extensions.grpc_service."
                            + "channel_credentials.insecure.v3.InsecureCredentials")
                    .build())
                .build())
            .build())
        .setProcessingMode(ProcessingMode.newBuilder()
            .setRequestHeaderMode(ProcessingMode.HeaderSendMode.SEND).build())
        .build();
    ExternalProcessorFilterConfig filterConfig =
        provider.parseFilterConfig(Any.pack(proto), filterContext).config;

    ExternalProcessorGrpc.ExternalProcessorImplBase extProcImpl =
        new ExternalProcessorGrpc.ExternalProcessorImplBase() {
          @Override
          public StreamObserver<ProcessingRequest> process(
              final StreamObserver<ProcessingResponse> responseObserver) {
            ((ServerCallStreamObserver<ProcessingResponse>) responseObserver).request(100);
            return new StreamObserver<ProcessingRequest>() {
              @Override
              public void onNext(ProcessingRequest request) {
                if (request.hasRequestHeaders()) {
                  responseObserver.onNext(ProcessingResponse.newBuilder()
                      .setRequestHeaders(HeadersResponse.newBuilder()
                          .setResponse(CommonResponse.newBuilder()
                              .setHeaderMutation(HeaderMutation.newBuilder()
                                  .addSetHeaders(
                                      io.envoyproxy.envoy.config.core.v3.HeaderValueOption
                                          .newBuilder()
                                          .setHeader(
                                              io.envoyproxy.envoy.config.core.v3.HeaderValue
                                                  .newBuilder()
                                                  .setKey("custom-ascii")
                                                  .setValue("legacy-val")
                                                  .setRawValue(ByteString.copyFromUtf8("raw-val"))
                                                  .build())
                                          .build())
                                  .build())
                              .build())
                          .build())
                      .build());
                }
              }

              @Override
              public void onError(Throwable t) {}

              @Override
              public void onCompleted() {
                responseObserver.onCompleted();
              }
            };
          }
        };
    grpcCleanup.register(InProcessServerBuilder.forName(uniqueExtProcServerName)
        .addService(extProcImpl)
        .directExecutor()
        .build().start());

    CachedChannelManager channelManager = new CachedChannelManager(config -> {
      return grpcCleanup.register(
          InProcessChannelBuilder.forName(uniqueExtProcServerName).directExecutor().build());
    });

    ExternalProcessorClientInterceptor interceptor = new ExternalProcessorClientInterceptor(
        filterConfig, channelManager, scheduler, FAKE_CONTEXT);

    final AtomicReference<Metadata> capturedHeaders = new AtomicReference<>();
    final CountDownLatch dataPlaneLatch = new CountDownLatch(1);
    MutableHandlerRegistry uniqueRegistry = new MutableHandlerRegistry();
    grpcCleanup.register(InProcessServerBuilder.forName(uniqueDataPlaneServerName)
        .fallbackHandlerRegistry(uniqueRegistry)
        .directExecutor()
        .build().start());
    uniqueRegistry.addService(ServerInterceptors.intercept(
        ServerServiceDefinition.builder("test.TestService")
            .addMethod(METHOD_SAY_HELLO, ServerCalls.asyncUnaryCall(
                (request, responseObserver) -> {
                  responseObserver.onNext("Hello " + request);
                  responseObserver.onCompleted();
                }))
            .build(),
        new ServerInterceptor() {
          @Override
          public <ReqT, RespT> ServerCall.Listener<ReqT> interceptCall(
              ServerCall<ReqT, RespT> call, Metadata headers, ServerCallHandler<ReqT, RespT> next) {
            capturedHeaders.set(headers);
            dataPlaneLatch.countDown();
            return next.startCall(call, headers);
          }
        }));

    ManagedChannel dataPlaneChannel =
        grpcCleanup.register(
            InProcessChannelBuilder.forName(uniqueDataPlaneServerName).directExecutor().build());

    CallOptions callOptions = DEFAULT_CALL_OPTIONS.withExecutor(MoreExecutors.directExecutor());
    ClientCall<String, String> proxyCall =
        interceptCall(interceptor, METHOD_SAY_HELLO, callOptions, dataPlaneChannel);
    proxyCall.start(new ClientCall.Listener<String>() {}, new Metadata());

    assertThat(dataPlaneLatch.await(5, TimeUnit.SECONDS)).isTrue();
    Metadata headersApplied = capturedHeaders.get();
    // It should have chosen raw_value ("raw-val") and ignored value ("legacy-val")
    assertThat(
        headersApplied.get(
            Metadata.Key.of("custom-ascii", Metadata.ASCII_STRING_MARSHALLER)))
        .isEqualTo("raw-val");

    proxyCall.cancel("Cleanup", null);
    channelManager.close();
  }

  @Test
  @SuppressWarnings("unchecked")
  public void deserialization_binaryHeader_validBase64() throws Exception {
    String uniqueExtProcServerName = InProcessServerBuilder.generateName();
    String uniqueDataPlaneServerName = InProcessServerBuilder.generateName();
    ExternalProcessor proto = ExternalProcessor.newBuilder()
        .setGrpcService(GrpcService.newBuilder()
            .setGoogleGrpc(GrpcService.GoogleGrpc.newBuilder()
                .setTargetUri("in-process:///" + uniqueExtProcServerName)
                .addChannelCredentialsPlugin(Any.newBuilder()
                    .setTypeUrl(
                        "type.googleapis.com/envoy.extensions.grpc_service."
                            + "channel_credentials.insecure.v3.InsecureCredentials")
                    .build())
                .build())
            .build())
        .setProcessingMode(ProcessingMode.newBuilder()
            .setRequestHeaderMode(ProcessingMode.HeaderSendMode.SEND).build())
        .build();
    ExternalProcessorFilterConfig filterConfig =
        provider.parseFilterConfig(Any.pack(proto), filterContext).config;

    ExternalProcessorGrpc.ExternalProcessorImplBase extProcImpl =
        new ExternalProcessorGrpc.ExternalProcessorImplBase() {
          @Override
          public StreamObserver<ProcessingRequest> process(
              final StreamObserver<ProcessingResponse> responseObserver) {
            ((ServerCallStreamObserver<ProcessingResponse>) responseObserver).request(100);
            return new StreamObserver<ProcessingRequest>() {
              @Override
              public void onNext(ProcessingRequest request) {
                if (request.hasRequestHeaders()) {
                  responseObserver.onNext(ProcessingResponse.newBuilder()
                      .setRequestHeaders(HeadersResponse.newBuilder()
                          .setResponse(CommonResponse.newBuilder()
                              .setHeaderMutation(HeaderMutation.newBuilder()
                                  .addSetHeaders(
                                      io.envoyproxy.envoy.config.core.v3.HeaderValueOption
                                          .newBuilder()
                                          .setHeader(
                                              io.envoyproxy.envoy.config.core.v3.HeaderValue
                                                  .newBuilder()
                                                  .setKey("custom-bin")
                                                  .setRawValue(
                                                      ByteString.copyFromUtf8("YmFy"))
                                                  .build())
                                          .build())
                                  .build())
                              .build())
                          .build())
                      .build());
                }
              }

              @Override
              public void onError(Throwable t) {}

              @Override
              public void onCompleted() {
                responseObserver.onCompleted();
              }
            };
          }
        };
    grpcCleanup.register(InProcessServerBuilder.forName(uniqueExtProcServerName)
        .addService(extProcImpl)
        .directExecutor()
        .build().start());

    CachedChannelManager channelManager = new CachedChannelManager(config -> {
      return grpcCleanup.register(
          InProcessChannelBuilder.forName(uniqueExtProcServerName).directExecutor().build());
    });

    ExternalProcessorClientInterceptor interceptor = new ExternalProcessorClientInterceptor(
        filterConfig, channelManager, scheduler, FAKE_CONTEXT);

    final AtomicReference<Metadata> capturedHeaders = new AtomicReference<>();
    final CountDownLatch dataPlaneLatch = new CountDownLatch(1);
    MutableHandlerRegistry uniqueRegistry = new MutableHandlerRegistry();
    grpcCleanup.register(InProcessServerBuilder.forName(uniqueDataPlaneServerName)
        .fallbackHandlerRegistry(uniqueRegistry)
        .directExecutor()
        .build().start());
    uniqueRegistry.addService(ServerInterceptors.intercept(
        ServerServiceDefinition.builder("test.TestService")
            .addMethod(METHOD_SAY_HELLO, ServerCalls.asyncUnaryCall(
                (request, responseObserver) -> {
                  responseObserver.onNext("Hello " + request);
                  responseObserver.onCompleted();
                }))
            .build(),
        new ServerInterceptor() {
          @Override
          public <ReqT, RespT> ServerCall.Listener<ReqT> interceptCall(
              ServerCall<ReqT, RespT> call, Metadata headers, ServerCallHandler<ReqT, RespT> next) {
            capturedHeaders.set(headers);
            dataPlaneLatch.countDown();
            return next.startCall(call, headers);
          }
        }));

    ManagedChannel dataPlaneChannel =
        grpcCleanup.register(
            InProcessChannelBuilder.forName(uniqueDataPlaneServerName).directExecutor().build());

    CallOptions callOptions = DEFAULT_CALL_OPTIONS.withExecutor(MoreExecutors.directExecutor());
    ClientCall<String, String> proxyCall =
        interceptCall(interceptor, METHOD_SAY_HELLO, callOptions, dataPlaneChannel);
    proxyCall.start(new ClientCall.Listener<String>() {}, new Metadata());

    assertThat(dataPlaneLatch.await(5, TimeUnit.SECONDS)).isTrue();
    Metadata headersApplied = capturedHeaders.get();
    // It should have base64 decoded "YmFy" to "bar"
    byte[] binValue =
        headersApplied.get(Metadata.Key.of("custom-bin", Metadata.BINARY_BYTE_MARSHALLER));
    assertThat(binValue).isEqualTo(new byte[]{'b', 'a', 'r'});

    proxyCall.cancel("Cleanup", null);
    channelManager.close();
  }

  @Test
  @SuppressWarnings("unchecked")
  public void deserialization_binaryHeader_invalidBase64_noError_fails() throws Exception {
    String uniqueExtProcServerName = InProcessServerBuilder.generateName();
    String uniqueDataPlaneServerName = InProcessServerBuilder.generateName();
    ExternalProcessor proto = ExternalProcessor.newBuilder()
        .setGrpcService(GrpcService.newBuilder()
            .setGoogleGrpc(GrpcService.GoogleGrpc.newBuilder()
                .setTargetUri("in-process:///" + uniqueExtProcServerName)
                .addChannelCredentialsPlugin(Any.newBuilder()
                    .setTypeUrl(
                        "type.googleapis.com/envoy.extensions.grpc_service."
                            + "channel_credentials.insecure.v3.InsecureCredentials")
                    .build())
                .build())
            .build())
        .setProcessingMode(ProcessingMode.newBuilder()
            .setRequestHeaderMode(ProcessingMode.HeaderSendMode.SEND).build())
        .build();
    ExternalProcessorFilterConfig filterConfig =
        provider.parseFilterConfig(Any.pack(proto), filterContext).config;

    ExternalProcessorGrpc.ExternalProcessorImplBase extProcImpl =
        new ExternalProcessorGrpc.ExternalProcessorImplBase() {
          @Override
          public StreamObserver<ProcessingRequest> process(
              final StreamObserver<ProcessingResponse> responseObserver) {
            ((ServerCallStreamObserver<ProcessingResponse>) responseObserver).request(100);
            return new StreamObserver<ProcessingRequest>() {
              @Override
              public void onNext(ProcessingRequest request) {
                if (request.hasRequestHeaders()) {
                  responseObserver.onNext(ProcessingResponse.newBuilder()
                      .setRequestHeaders(HeadersResponse.newBuilder()
                          .setResponse(CommonResponse.newBuilder()
                              .setHeaderMutation(HeaderMutation.newBuilder()
                                  .addSetHeaders(
                                      io.envoyproxy.envoy.config.core.v3.HeaderValueOption
                                          .newBuilder()
                                          .setHeader(
                                              io.envoyproxy.envoy.config.core.v3.HeaderValue
                                                  .newBuilder()
                                                  .setKey("custom-bin")
                                                  .setRawValue(
                                                      ByteString.copyFromUtf8("invalid_base64!"))
                                                  .build())
                                          .build())
                                  .build())
                              .build())
                          .build())
                      .build());
                }
              }

              @Override
              public void onError(Throwable t) {}

              @Override
              public void onCompleted() {
                responseObserver.onCompleted();
              }
            };
          }
        };
    grpcCleanup.register(InProcessServerBuilder.forName(uniqueExtProcServerName)
        .addService(extProcImpl)
        .directExecutor()
        .build().start());

    CachedChannelManager channelManager = new CachedChannelManager(config -> {
      return grpcCleanup.register(
          InProcessChannelBuilder.forName(uniqueExtProcServerName).directExecutor().build());
    });

    ExternalProcessorClientInterceptor interceptor = new ExternalProcessorClientInterceptor(
        filterConfig, channelManager, scheduler, FAKE_CONTEXT);

    ManagedChannel dataPlaneChannel =
        grpcCleanup.register(
            InProcessChannelBuilder.forName(uniqueDataPlaneServerName).directExecutor().build());

    CallOptions callOptions = DEFAULT_CALL_OPTIONS.withExecutor(MoreExecutors.directExecutor());
    ClientCall<String, String> proxyCall =
        interceptCall(interceptor, METHOD_SAY_HELLO, callOptions, dataPlaneChannel);

    final AtomicReference<Status> capturedStatus = new AtomicReference<>();
    final CountDownLatch callClosedLatch = new CountDownLatch(1);
    proxyCall.start(new ClientCall.Listener<String>() {
      @Override
      public void onClose(Status status, Metadata trailers) {
        capturedStatus.set(status);
        callClosedLatch.countDown();
      }
    }, new Metadata());

    assertThat(callClosedLatch.await(5, TimeUnit.SECONDS)).isTrue();
    assertThat(capturedStatus.get().getCode()).isEqualTo(Status.Code.INTERNAL);
    assertThat(capturedStatus.get().getCause()).isInstanceOf(IllegalArgumentException.class);

    channelManager.close();
  }

  @Test
  @SuppressWarnings("unchecked")
  public void deserialization_binaryHeader_invalidBase64_failsCall() throws Exception {
    String uniqueExtProcServerName = InProcessServerBuilder.generateName();
    String uniqueDataPlaneServerName = InProcessServerBuilder.generateName();
    ExternalProcessor proto = ExternalProcessor.newBuilder()
        .setGrpcService(GrpcService.newBuilder()
            .setGoogleGrpc(GrpcService.GoogleGrpc.newBuilder()
                .setTargetUri("in-process:///" + uniqueExtProcServerName)
                .addChannelCredentialsPlugin(Any.newBuilder()
                    .setTypeUrl(
                        "type.googleapis.com/envoy.extensions.grpc_service."
                            + "channel_credentials.insecure.v3.InsecureCredentials")
                    .build())
                .build())
            .build())
        .setProcessingMode(ProcessingMode.newBuilder()
            .setRequestHeaderMode(ProcessingMode.HeaderSendMode.SEND).build())
        .setMutationRules(
            io.envoyproxy.envoy.config.common.mutation_rules.v3.HeaderMutationRules
                .newBuilder()
                .setDisallowIsError(com.google.protobuf.BoolValue.of(true))
                .build())
        .build();
    ExternalProcessorFilterConfig filterConfig =
        provider.parseFilterConfig(Any.pack(proto), filterContext).config;

    ExternalProcessorGrpc.ExternalProcessorImplBase extProcImpl =
        new ExternalProcessorGrpc.ExternalProcessorImplBase() {
          @Override
          public StreamObserver<ProcessingRequest> process(
              final StreamObserver<ProcessingResponse> responseObserver) {
            ((ServerCallStreamObserver<ProcessingResponse>) responseObserver).request(100);
            return new StreamObserver<ProcessingRequest>() {
              @Override
              public void onNext(ProcessingRequest request) {
                if (request.hasRequestHeaders()) {
                  responseObserver.onNext(ProcessingResponse.newBuilder()
                      .setRequestHeaders(HeadersResponse.newBuilder()
                          .setResponse(CommonResponse.newBuilder()
                              .setHeaderMutation(HeaderMutation.newBuilder()
                                  .addSetHeaders(
                                      io.envoyproxy.envoy.config.core.v3.HeaderValueOption
                                          .newBuilder()
                                          .setHeader(
                                              io.envoyproxy.envoy.config.core.v3.HeaderValue
                                                  .newBuilder()
                                                  .setKey("custom-bin")
                                                  .setRawValue(
                                                      ByteString.copyFromUtf8("invalid_base64!"))
                                                  .build())
                                          .build())
                                  .build())
                              .build())
                          .build())
                      .build());
                }
              }

              @Override
              public void onError(Throwable t) {}

              @Override
              public void onCompleted() {
                responseObserver.onCompleted();
              }
            };
          }
        };
    grpcCleanup.register(InProcessServerBuilder.forName(uniqueExtProcServerName)
        .addService(extProcImpl)
        .directExecutor()
        .build().start());

    CachedChannelManager channelManager = new CachedChannelManager(config -> {
      return grpcCleanup.register(
          InProcessChannelBuilder.forName(uniqueExtProcServerName).directExecutor().build());
    });

    ExternalProcessorClientInterceptor interceptor = new ExternalProcessorClientInterceptor(
        filterConfig, channelManager, scheduler, FAKE_CONTEXT);

    ManagedChannel dataPlaneChannel =
        grpcCleanup.register(
            InProcessChannelBuilder.forName(uniqueDataPlaneServerName).directExecutor().build());

    CallOptions callOptions = DEFAULT_CALL_OPTIONS.withExecutor(MoreExecutors.directExecutor());
    ClientCall<String, String> proxyCall =
        interceptCall(interceptor, METHOD_SAY_HELLO, callOptions, dataPlaneChannel);

    final AtomicReference<Status> capturedStatus = new AtomicReference<>();
    final CountDownLatch callClosedLatch = new CountDownLatch(1);
    proxyCall.start(new ClientCall.Listener<String>() {
      @Override
      public void onClose(Status status, Metadata trailers) {
        capturedStatus.set(status);
        callClosedLatch.countDown();
      }
    }, new Metadata());

    assertThat(callClosedLatch.await(5, TimeUnit.SECONDS)).isTrue();
    assertThat(capturedStatus.get().getCode()).isEqualTo(Status.Code.INTERNAL);
    assertThat(capturedStatus.get().getCause()).isInstanceOf(IllegalArgumentException.class);

    channelManager.close();
  }

  @Test
  @SuppressWarnings("unchecked")
  public void deserialization_asciiHeader_invalidChars_noError_fails() throws Exception {
    String uniqueExtProcServerName = InProcessServerBuilder.generateName();
    String uniqueDataPlaneServerName = InProcessServerBuilder.generateName();
    ExternalProcessor proto = ExternalProcessor.newBuilder()
        .setGrpcService(GrpcService.newBuilder()
            .setGoogleGrpc(GrpcService.GoogleGrpc.newBuilder()
                .setTargetUri("in-process:///" + uniqueExtProcServerName)
                .addChannelCredentialsPlugin(Any.newBuilder()
                    .setTypeUrl(
                        "type.googleapis.com/envoy.extensions.grpc_service."
                            + "channel_credentials.insecure.v3.InsecureCredentials")
                    .build())
                .build())
            .build())
        .setProcessingMode(ProcessingMode.newBuilder()
            .setRequestHeaderMode(ProcessingMode.HeaderSendMode.SEND).build())
        .build();
    ExternalProcessorFilterConfig filterConfig =
        provider.parseFilterConfig(Any.pack(proto), filterContext).config;

    ExternalProcessorGrpc.ExternalProcessorImplBase extProcImpl =
        new ExternalProcessorGrpc.ExternalProcessorImplBase() {
          @Override
          public StreamObserver<ProcessingRequest> process(
              final StreamObserver<ProcessingResponse> responseObserver) {
            ((ServerCallStreamObserver<ProcessingResponse>) responseObserver).request(100);
            return new StreamObserver<ProcessingRequest>() {
              @Override
              public void onNext(ProcessingRequest request) {
                if (request.hasRequestHeaders()) {
                  responseObserver.onNext(ProcessingResponse.newBuilder()
                      .setRequestHeaders(HeadersResponse.newBuilder()
                          .setResponse(CommonResponse.newBuilder()
                              .setHeaderMutation(HeaderMutation.newBuilder()
                                  .addSetHeaders(
                                      io.envoyproxy.envoy.config.core.v3.HeaderValueOption
                                          .newBuilder()
                                          .setHeader(
                                              io.envoyproxy.envoy.config.core.v3.HeaderValue
                                                  .newBuilder()
                                                  .setKey("custom-ascii")
                                                  .setRawValue(
                                                      ByteString.copyFromUtf8(
                                                          "value_with_newline\n"))
                                                  .build())
                                          .build())
                                  .build())
                              .build())
                          .build())
                      .build());
                }
              }

              @Override
              public void onError(Throwable t) {}

              @Override
              public void onCompleted() {
                responseObserver.onCompleted();
              }
            };
          }
        };
    grpcCleanup.register(InProcessServerBuilder.forName(uniqueExtProcServerName)
        .addService(extProcImpl)
        .directExecutor()
        .build().start());

    CachedChannelManager channelManager = new CachedChannelManager(config -> {
      return grpcCleanup.register(
          InProcessChannelBuilder.forName(uniqueExtProcServerName).directExecutor().build());
    });

    ExternalProcessorClientInterceptor interceptor = new ExternalProcessorClientInterceptor(
        filterConfig, channelManager, scheduler, FAKE_CONTEXT);

    ManagedChannel dataPlaneChannel =
        grpcCleanup.register(
            InProcessChannelBuilder.forName(uniqueDataPlaneServerName).directExecutor().build());

    CallOptions callOptions = DEFAULT_CALL_OPTIONS.withExecutor(MoreExecutors.directExecutor());
    ClientCall<String, String> proxyCall =
        interceptCall(interceptor, METHOD_SAY_HELLO, callOptions, dataPlaneChannel);

    final AtomicReference<Status> capturedStatus = new AtomicReference<>();
    final CountDownLatch callClosedLatch = new CountDownLatch(1);
    proxyCall.start(new ClientCall.Listener<String>() {
      @Override
      public void onClose(Status status, Metadata trailers) {
        capturedStatus.set(status);
        callClosedLatch.countDown();
      }
    }, new Metadata());

    assertThat(callClosedLatch.await(5, TimeUnit.SECONDS)).isTrue();
    assertThat(capturedStatus.get().getCode()).isEqualTo(Status.Code.INTERNAL);
    assertThat(capturedStatus.get().getCause()).isInstanceOf(IllegalArgumentException.class);

    channelManager.close();
  }

  @Test
  @SuppressWarnings("unchecked")
  public void deserialization_asciiHeader_invalidCharacters_failsCall() throws Exception {
    String uniqueExtProcServerName = InProcessServerBuilder.generateName();
    String uniqueDataPlaneServerName = InProcessServerBuilder.generateName();
    ExternalProcessor proto = ExternalProcessor.newBuilder()
        .setGrpcService(GrpcService.newBuilder()
            .setGoogleGrpc(GrpcService.GoogleGrpc.newBuilder()
                .setTargetUri("in-process:///" + uniqueExtProcServerName)
                .addChannelCredentialsPlugin(Any.newBuilder()
                    .setTypeUrl(
                        "type.googleapis.com/envoy.extensions.grpc_service."
                            + "channel_credentials.insecure.v3.InsecureCredentials")
                    .build())
                .build())
            .build())
        .setProcessingMode(ProcessingMode.newBuilder()
            .setRequestHeaderMode(ProcessingMode.HeaderSendMode.SEND).build())
        .setMutationRules(
            io.envoyproxy.envoy.config.common.mutation_rules.v3.HeaderMutationRules
                .newBuilder()
                .setDisallowIsError(com.google.protobuf.BoolValue.of(true))
                .build())
        .build();
    ExternalProcessorFilterConfig filterConfig =
        provider.parseFilterConfig(Any.pack(proto), filterContext).config;

    ExternalProcessorGrpc.ExternalProcessorImplBase extProcImpl =
        new ExternalProcessorGrpc.ExternalProcessorImplBase() {
          @Override
          public StreamObserver<ProcessingRequest> process(
              final StreamObserver<ProcessingResponse> responseObserver) {
            ((ServerCallStreamObserver<ProcessingResponse>) responseObserver).request(100);
            return new StreamObserver<ProcessingRequest>() {
              @Override
              public void onNext(ProcessingRequest request) {
                if (request.hasRequestHeaders()) {
                  responseObserver.onNext(ProcessingResponse.newBuilder()
                      .setRequestHeaders(HeadersResponse.newBuilder()
                          .setResponse(CommonResponse.newBuilder()
                              .setHeaderMutation(HeaderMutation.newBuilder()
                                  .addSetHeaders(
                                      io.envoyproxy.envoy.config.core.v3.HeaderValueOption
                                          .newBuilder()
                                          .setHeader(
                                              io.envoyproxy.envoy.config.core.v3.HeaderValue
                                                  .newBuilder()
                                                  .setKey("custom-ascii")
                                                  .setRawValue(
                                                      ByteString.copyFromUtf8(
                                                          "value_with_newline\n"))
                                                  .build())
                                          .build())
                                  .build())
                              .build())
                          .build())
                      .build());
                }
              }

              @Override
              public void onError(Throwable t) {}

              @Override
              public void onCompleted() {
                responseObserver.onCompleted();
              }
            };
          }
        };
    grpcCleanup.register(InProcessServerBuilder.forName(uniqueExtProcServerName)
        .addService(extProcImpl)
        .directExecutor()
        .build().start());

    CachedChannelManager channelManager = new CachedChannelManager(config -> {
      return grpcCleanup.register(
          InProcessChannelBuilder.forName(uniqueExtProcServerName).directExecutor().build());
    });

    ExternalProcessorClientInterceptor interceptor = new ExternalProcessorClientInterceptor(
        filterConfig, channelManager, scheduler, FAKE_CONTEXT);

    ManagedChannel dataPlaneChannel =
        grpcCleanup.register(
            InProcessChannelBuilder.forName(uniqueDataPlaneServerName).directExecutor().build());

    CallOptions callOptions = DEFAULT_CALL_OPTIONS.withExecutor(MoreExecutors.directExecutor());
    ClientCall<String, String> proxyCall =
        interceptCall(interceptor, METHOD_SAY_HELLO, callOptions, dataPlaneChannel);

    final AtomicReference<Status> capturedStatus = new AtomicReference<>();
    final CountDownLatch callClosedLatch = new CountDownLatch(1);
    proxyCall.start(new ClientCall.Listener<String>() {
      @Override
      public void onClose(Status status, Metadata trailers) {
        capturedStatus.set(status);
        callClosedLatch.countDown();
      }
    }, new Metadata());

    assertThat(callClosedLatch.await(5, TimeUnit.SECONDS)).isTrue();
    assertThat(capturedStatus.get().getCode()).isEqualTo(Status.Code.INTERNAL);
    assertThat(capturedStatus.get().getCause()).isInstanceOf(IllegalArgumentException.class);

    channelManager.close();
  }

  @Test
  @SuppressWarnings("unchecked")
  public void deserialization_headerValue_tooLong_noError_fails() throws Exception {
    String uniqueExtProcServerName = InProcessServerBuilder.generateName();
    String uniqueDataPlaneServerName = InProcessServerBuilder.generateName();
    ExternalProcessor proto = ExternalProcessor.newBuilder()
        .setGrpcService(GrpcService.newBuilder()
            .setGoogleGrpc(GrpcService.GoogleGrpc.newBuilder()
                .setTargetUri("in-process:///" + uniqueExtProcServerName)
                .addChannelCredentialsPlugin(Any.newBuilder()
                    .setTypeUrl(
                        "type.googleapis.com/envoy.extensions.grpc_service."
                            + "channel_credentials.insecure.v3.InsecureCredentials")
                    .build())
                .build())
            .build())
        .setProcessingMode(ProcessingMode.newBuilder()
            .setRequestHeaderMode(ProcessingMode.HeaderSendMode.SEND).build())
        .build();
    ExternalProcessorFilterConfig filterConfig =
        provider.parseFilterConfig(Any.pack(proto), filterContext).config;

    String longValue = new String(new char[16385]).replace('\0', 'v');

    ExternalProcessorGrpc.ExternalProcessorImplBase extProcImpl =
        new ExternalProcessorGrpc.ExternalProcessorImplBase() {
          @Override
          public StreamObserver<ProcessingRequest> process(
              final StreamObserver<ProcessingResponse> responseObserver) {
            ((ServerCallStreamObserver<ProcessingResponse>) responseObserver).request(100);
            return new StreamObserver<ProcessingRequest>() {
              @Override
              public void onNext(ProcessingRequest request) {
                if (request.hasRequestHeaders()) {
                  responseObserver.onNext(ProcessingResponse.newBuilder()
                      .setRequestHeaders(HeadersResponse.newBuilder()
                          .setResponse(CommonResponse.newBuilder()
                              .setHeaderMutation(HeaderMutation.newBuilder()
                                  .addSetHeaders(
                                      io.envoyproxy.envoy.config.core.v3.HeaderValueOption
                                          .newBuilder()
                                          .setHeader(
                                              io.envoyproxy.envoy.config.core.v3.HeaderValue
                                                  .newBuilder()
                                                  .setKey("custom-ascii")
                                                  .setRawValue(ByteString.copyFromUtf8(longValue))
                                                  .build())
                                          .build())
                                  .build())
                              .build())
                          .build())
                      .build());
                }
              }

              @Override
              public void onError(Throwable t) {}

              @Override
              public void onCompleted() {
                responseObserver.onCompleted();
              }
            };
          }
        };
    grpcCleanup.register(InProcessServerBuilder.forName(uniqueExtProcServerName)
        .addService(extProcImpl)
        .directExecutor()
        .build().start());

    CachedChannelManager channelManager = new CachedChannelManager(config -> {
      return grpcCleanup.register(
          InProcessChannelBuilder.forName(uniqueExtProcServerName).directExecutor().build());
    });

    ExternalProcessorClientInterceptor interceptor = new ExternalProcessorClientInterceptor(
        filterConfig, channelManager, scheduler, FAKE_CONTEXT);

    ManagedChannel dataPlaneChannel =
        grpcCleanup.register(
            InProcessChannelBuilder.forName(uniqueDataPlaneServerName).directExecutor().build());

    CallOptions callOptions = DEFAULT_CALL_OPTIONS.withExecutor(MoreExecutors.directExecutor());
    ClientCall<String, String> proxyCall =
        interceptCall(interceptor, METHOD_SAY_HELLO, callOptions, dataPlaneChannel);

    final AtomicReference<Status> capturedStatus = new AtomicReference<>();
    final CountDownLatch callClosedLatch = new CountDownLatch(1);
    proxyCall.start(new ClientCall.Listener<String>() {
      @Override
      public void onClose(Status status, Metadata trailers) {
        capturedStatus.set(status);
        callClosedLatch.countDown();
      }
    }, new Metadata());

    assertThat(callClosedLatch.await(5, TimeUnit.SECONDS)).isTrue();
    assertThat(capturedStatus.get().getCode()).isEqualTo(Status.Code.INTERNAL);
    assertThat(capturedStatus.get().getCause()).isInstanceOf(IllegalArgumentException.class);

    channelManager.close();
  }

  @Test
  @SuppressWarnings("unchecked")
  public void deserialization_headerValue_tooLong_failsCall() throws Exception {
    String uniqueExtProcServerName = InProcessServerBuilder.generateName();
    String uniqueDataPlaneServerName = InProcessServerBuilder.generateName();
    // Enable disallowIsError = true in mutation rules
    ExternalProcessor proto = ExternalProcessor.newBuilder()
        .setGrpcService(GrpcService.newBuilder()
            .setGoogleGrpc(GrpcService.GoogleGrpc.newBuilder()
                .setTargetUri("in-process:///" + uniqueExtProcServerName)
                .addChannelCredentialsPlugin(Any.newBuilder()
                    .setTypeUrl(
                        "type.googleapis.com/envoy.extensions.grpc_service."
                            + "channel_credentials.insecure.v3.InsecureCredentials")
                    .build())
                .build())
            .build())
        .setProcessingMode(ProcessingMode.newBuilder()
            .setRequestHeaderMode(ProcessingMode.HeaderSendMode.SEND).build())
        .setMutationRules(
            io.envoyproxy.envoy.config.common.mutation_rules.v3.HeaderMutationRules
                .newBuilder()
                .setDisallowIsError(com.google.protobuf.BoolValue.of(false))
                .build())
        .build();
    ExternalProcessorFilterConfig filterConfig =
        provider.parseFilterConfig(Any.pack(proto), filterContext).config;

    // Create a value that is 16385 characters long (exceeding 16384 limit)
    String longValue = new String(new char[16385]).replace('\0', 'v');

    ExternalProcessorGrpc.ExternalProcessorImplBase extProcImpl =
        new ExternalProcessorGrpc.ExternalProcessorImplBase() {
          @Override
          public StreamObserver<ProcessingRequest> process(
              final StreamObserver<ProcessingResponse> responseObserver) {
            ((ServerCallStreamObserver<ProcessingResponse>) responseObserver).request(100);
            return new StreamObserver<ProcessingRequest>() {
              @Override
              public void onNext(ProcessingRequest request) {
                if (request.hasRequestHeaders()) {
                  responseObserver.onNext(ProcessingResponse.newBuilder()
                      .setRequestHeaders(HeadersResponse.newBuilder()
                          .setResponse(CommonResponse.newBuilder()
                              .setHeaderMutation(HeaderMutation.newBuilder()
                                  .addSetHeaders(
                                      io.envoyproxy.envoy.config.core.v3.HeaderValueOption
                                          .newBuilder()
                                          .setHeader(
                                              io.envoyproxy.envoy.config.core.v3.HeaderValue
                                                  .newBuilder()
                                                  .setKey("custom-ascii")
                                                  .setRawValue(ByteString.copyFromUtf8(longValue))
                                                  .build())
                                          .build())
                                  .build())
                              .build())
                          .build())
                      .build());
                }
              }

              @Override
              public void onError(Throwable t) {}

              @Override
              public void onCompleted() {
                responseObserver.onCompleted();
              }
            };
          }
        };
    grpcCleanup.register(InProcessServerBuilder.forName(uniqueExtProcServerName)
        .addService(extProcImpl)
        .directExecutor()
        .build().start());

    CachedChannelManager channelManager = new CachedChannelManager(config -> {
      return grpcCleanup.register(
          InProcessChannelBuilder.forName(uniqueExtProcServerName).directExecutor().build());
    });

    ExternalProcessorClientInterceptor interceptor = new ExternalProcessorClientInterceptor(
        filterConfig, channelManager, scheduler, FAKE_CONTEXT);

    ManagedChannel dataPlaneChannel =
        grpcCleanup.register(
            InProcessChannelBuilder.forName(uniqueDataPlaneServerName).directExecutor().build());

    CallOptions callOptions = DEFAULT_CALL_OPTIONS.withExecutor(MoreExecutors.directExecutor());
    ClientCall<String, String> proxyCall =
        interceptCall(interceptor, METHOD_SAY_HELLO, callOptions, dataPlaneChannel);

    final AtomicReference<Status> capturedStatus = new AtomicReference<>();
    final CountDownLatch callClosedLatch = new CountDownLatch(1);
    proxyCall.start(new ClientCall.Listener<String>() {
      @Override
      public void onClose(Status status, Metadata trailers) {
        capturedStatus.set(status);
        callClosedLatch.countDown();
      }
    }, new Metadata());

    assertThat(callClosedLatch.await(5, TimeUnit.SECONDS)).isTrue();
    // The call should fail unconditionally due to IllegalArgumentException
    assertThat(capturedStatus.get().getCode()).isEqualTo(Status.Code.INTERNAL);
    assertThat(capturedStatus.get().getCause()).isInstanceOf(IllegalArgumentException.class);

    channelManager.close();
  }

  private static <ReqT, RespT> ClientCall<ReqT, RespT> interceptCall(
      ExternalProcessorClientInterceptor interceptor,
      MethodDescriptor<ReqT, RespT> method,
      CallOptions callOptions,
      Channel next) {
    Channel intercepted = ClientInterceptors.interceptForward(
        next,
        Arrays.asList(new XdsNameResolver.RawMessageClientInterceptor(), interceptor));
    return intercepted.newCall(method, callOptions);
  }

  private void shutdownAndAwaitTermination(ExecutorService executor) {
    executor.shutdown();
    try {
      if (!executor.awaitTermination(5, TimeUnit.SECONDS)) {
        executor.shutdownNow();
      }
    } catch (InterruptedException e) {
      executor.shutdownNow();
      Thread.currentThread().interrupt();
    }
  }
}
