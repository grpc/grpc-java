# Shipped to apps in the AAR. See consumerProguardFiles in build.gradle.

# UdsServerBuilder and UdsChannelBuilder call grpc-okhttp by reflection, so a shrinker can't see
# that these methods are used. Keep them, but only in apps that use the builder in question.
-if class io.grpc.android.UdsServerBuilder
-keepclassmembers class io.grpc.okhttp.OkHttpServerBuilder {
    public static io.grpc.okhttp.OkHttpServerBuilder forPort(java.net.SocketAddress, io.grpc.ServerCredentials);
    public io.grpc.okhttp.OkHttpServerBuilder socketFactory(javax.net.ServerSocketFactory);
}

-if class io.grpc.android.UdsChannelBuilder
-keepclassmembers class io.grpc.okhttp.OkHttpChannelBuilder {
    public static io.grpc.okhttp.OkHttpChannelBuilder forTarget(java.lang.String, io.grpc.ChannelCredentials);
    public io.grpc.okhttp.OkHttpChannelBuilder socketFactory(javax.net.SocketFactory);
}
