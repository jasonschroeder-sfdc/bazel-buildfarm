// Copyright 2017-2026 The Buildfarm Authors. All rights reserved.
//
// Licensed under the Apache License, Version 2.0 (the "License");
// you may not use this file except in compliance with the License.
// You may obtain a copy of the License at
//
//    https://www.apache.org/licenses/LICENSE-2.0
//
// Unless required by applicable law or agreed to in writing, software
// distributed under the License is distributed on an "AS IS" BASIS,
// WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
// See the License for the specific language governing permissions and
// limitations under the License.

package build.buildfarm.common.grpc;

import build.bazel.remote.execution.v2.RequestMetadata;
import com.google.common.annotations.VisibleForTesting;
import io.grpc.ClientInterceptor;
import io.grpc.Context;
import io.grpc.Contexts;
import io.grpc.ForwardingServerCallListener.SimpleForwardingServerCallListener;
import io.grpc.Metadata;
import io.grpc.ServerCall;
import io.grpc.ServerCall.Listener;
import io.grpc.ServerCallHandler;
import io.grpc.ServerInterceptor;
import io.grpc.protobuf.ProtoUtils;
import io.grpc.stub.MetadataUtils;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Consumer;
import org.jspecify.annotations.Nullable;
import org.slf4j.MDC;

/** Utility functions to handle Metadata for remote Grpc calls. */
public final class TracingMetadataUtils {
  private TracingMetadataUtils() {}

  private static final Context.Key<RequestMetadata> CONTEXT_KEY =
      Context.key("remote-grpc-metadata");

  @VisibleForTesting
  public static final Metadata.Key<RequestMetadata> METADATA_KEY =
      ProtoUtils.keyForProto(RequestMetadata.getDefaultInstance());

  /** Fetches a {@link RequestMetadata} defined on the current context, or the default instance. */
  public static RequestMetadata fromCurrentContext() {
    RequestMetadata metadata = CONTEXT_KEY.get();
    if (metadata == null) {
      metadata = RequestMetadata.getDefaultInstance();
    }
    return metadata;
  }

  /**
   * Extracts a {@link RequestMetadata} from a {@link Metadata} and returns it if it exists. If it
   * does not exist, returns {@code null}.
   */
  public static @Nullable RequestMetadata requestMetadataFromHeaders(Metadata headers) {
    return headers.get(METADATA_KEY);
  }

  public static ClientInterceptor attachMetadataInterceptor(RequestMetadata metadata) {
    Metadata headers = new Metadata();
    headers.put(METADATA_KEY, metadata);
    return MetadataUtils.newAttachHeadersInterceptor(headers);
  }

  /** GRPC interceptor to add logging metadata to the GRPC context. */
  public static class ServerHeadersInterceptor implements ServerInterceptor {
    private final Consumer<RequestMetadata> onMetadata;

    public ServerHeadersInterceptor(Consumer<RequestMetadata> onMetadata) {
      this.onMetadata = onMetadata;
    }

    @Override
    @SuppressWarnings("PMD.GenericsNaming")
    public <ReqT, RespT> Listener<ReqT> interceptCall(
        ServerCall<ReqT, RespT> call, Metadata headers, ServerCallHandler<ReqT, RespT> next) {
      RequestMetadata meta = requestMetadataFromHeaders(headers);
      if (meta == null) {
        meta = RequestMetadata.getDefaultInstance();
      } else {
        onMetadata.accept(meta);
      }
      Context ctx = Context.current().withValue(CONTEXT_KEY, meta);
      Map<String, String> mdc = mdcFor(meta);
      Listener<ReqT> listener = Contexts.interceptCall(ctx, call, headers, next);
      return mdc.isEmpty() ? listener : new MdcListener<>(listener, mdc);
    }
  }

  @VisibleForTesting public static final String MDC_TOOL_INVOCATION_ID = "tool_invocation_id";

  @VisibleForTesting
  public static final String MDC_CORRELATED_INVOCATIONS_ID = "correlated_invocations_id";

  @VisibleForTesting public static final String MDC_ACTION_ID = "action_id";

  private static Map<String, String> mdcFor(RequestMetadata meta) {
    Map<String, String> mdc = new LinkedHashMap<>();
    putIfNotEmpty(mdc, MDC_TOOL_INVOCATION_ID, meta.getToolInvocationId());
    putIfNotEmpty(mdc, MDC_CORRELATED_INVOCATIONS_ID, meta.getCorrelatedInvocationsId());
    putIfNotEmpty(mdc, MDC_ACTION_ID, meta.getActionId());
    return mdc;
  }

  private static void putIfNotEmpty(Map<String, String> map, String key, String value) {
    if (!value.isEmpty()) {
      map.put(key, value);
    }
  }

  /**
   * Applies request metadata to the SLF4J MDC for the duration of each listener callback. MDC is
   * thread-local and gRPC may deliver callbacks on different threads, so it is set and restored
   * around every callback rather than once per call. Prior values are restored, not just removed,
   * so nested or pooled-thread usage is not clobbered.
   */
  private static final class MdcListener<ReqT> extends SimpleForwardingServerCallListener<ReqT> {
    private final Map<String, String> mdc;

    MdcListener(Listener<ReqT> delegate, Map<String, String> mdc) {
      super(delegate);
      this.mdc = mdc;
    }

    private void run(Runnable callback) {
      Map<String, String> previous = new LinkedHashMap<>();
      for (Map.Entry<String, String> entry : mdc.entrySet()) {
        previous.put(entry.getKey(), MDC.get(entry.getKey()));
        MDC.put(entry.getKey(), entry.getValue());
      }
      try {
        callback.run();
      } finally {
        for (Map.Entry<String, String> entry : previous.entrySet()) {
          if (entry.getValue() == null) {
            MDC.remove(entry.getKey());
          } else {
            MDC.put(entry.getKey(), entry.getValue());
          }
        }
      }
    }

    @Override
    public void onMessage(ReqT message) {
      run(() -> super.onMessage(message));
    }

    @Override
    public void onHalfClose() {
      run(super::onHalfClose);
    }

    @Override
    public void onCancel() {
      run(super::onCancel);
    }

    @Override
    public void onComplete() {
      run(super::onComplete);
    }

    @Override
    public void onReady() {
      run(super::onReady);
    }
  }
}
