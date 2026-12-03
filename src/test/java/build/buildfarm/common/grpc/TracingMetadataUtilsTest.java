// Copyright 2026 The Buildfarm Authors. All rights reserved.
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

import static build.buildfarm.common.grpc.TracingMetadataUtils.MDC_ACTION_ID;
import static build.buildfarm.common.grpc.TracingMetadataUtils.MDC_CORRELATED_INVOCATIONS_ID;
import static build.buildfarm.common.grpc.TracingMetadataUtils.MDC_TOOL_INVOCATION_ID;
import static com.google.common.truth.Truth.assertThat;
import static org.junit.Assert.assertThrows;
import static org.mockito.Mockito.mock;

import build.bazel.remote.execution.v2.RequestMetadata;
import build.buildfarm.common.grpc.TracingMetadataUtils.ServerHeadersInterceptor;
import io.grpc.Metadata;
import io.grpc.ServerCall;
import io.grpc.ServerCall.Listener;
import io.grpc.ServerCallHandler;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.After;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;
import org.slf4j.MDC;

@RunWith(JUnit4.class)
public class TracingMetadataUtilsTest {
  @After
  public void clearMdc() {
    MDC.clear();
  }

  private static Metadata headersFor(RequestMetadata meta) {
    Metadata headers = new Metadata();
    headers.put(TracingMetadataUtils.METADATA_KEY, meta);
    return headers;
  }

  @SuppressWarnings("unchecked")
  private static Listener<String> intercept(
      Metadata headers, Runnable onHalfClose, AtomicReference<String> seenOnMessage) {
    ServerCallHandler<String, String> next =
        (call, h) ->
            new Listener<String>() {
              @Override
              public void onMessage(String message) {
                seenOnMessage.set(MDC.get(MDC_TOOL_INVOCATION_ID));
              }

              @Override
              public void onHalfClose() {
                onHalfClose.run();
              }
            };
    return new ServerHeadersInterceptor(m -> {})
        .interceptCall(mock(ServerCall.class), headers, next);
  }

  @Test
  public void mdcIsSetDuringCallbackAndClearedAfter() {
    RequestMetadata meta =
        RequestMetadata.newBuilder()
            .setToolInvocationId("tool")
            .setCorrelatedInvocationsId("corr")
            .setActionId("action")
            .build();
    AtomicReference<String> seen = new AtomicReference<>();
    Listener<String> listener =
        intercept(
            headersFor(meta),
            () ->
                seen.set(
                    MDC.get(MDC_TOOL_INVOCATION_ID)
                        + "/"
                        + MDC.get(MDC_CORRELATED_INVOCATIONS_ID)
                        + "/"
                        + MDC.get(MDC_ACTION_ID)),
            new AtomicReference<>());

    listener.onHalfClose();

    assertThat(seen.get()).isEqualTo("tool/corr/action");
    assertThat(MDC.get(MDC_TOOL_INVOCATION_ID)).isNull();
    assertThat(MDC.get(MDC_CORRELATED_INVOCATIONS_ID)).isNull();
    assertThat(MDC.get(MDC_ACTION_ID)).isNull();
  }

  @Test
  public void mdcIsClearedWhenHandlerThrows() {
    RequestMetadata meta = RequestMetadata.newBuilder().setToolInvocationId("tool").build();
    Listener<String> listener =
        intercept(
            headersFor(meta),
            () -> {
              throw new IllegalStateException("boom");
            },
            new AtomicReference<>());

    assertThrows(IllegalStateException.class, listener::onHalfClose);

    assertThat(MDC.get(MDC_TOOL_INVOCATION_ID)).isNull();
  }

  @Test
  public void emptyFieldsAreOmittedAndPriorValuesRestored() {
    RequestMetadata meta = RequestMetadata.newBuilder().setToolInvocationId("tool").build();
    MDC.put(MDC_TOOL_INVOCATION_ID, "outer");
    AtomicReference<String> seen = new AtomicReference<>();
    AtomicReference<String> action = new AtomicReference<>("unset");
    Listener<String> listener =
        intercept(
            headersFor(meta),
            () -> {
              seen.set(MDC.get(MDC_TOOL_INVOCATION_ID));
              action.set(MDC.get(MDC_ACTION_ID));
            },
            new AtomicReference<>());

    listener.onHalfClose();

    assertThat(seen.get()).isEqualTo("tool");
    assertThat(action.get()).isNull();
    assertThat(MDC.get(MDC_TOOL_INVOCATION_ID)).isEqualTo("outer");
  }

  @Test
  public void onMessageSeesMdc() {
    RequestMetadata meta = RequestMetadata.newBuilder().setToolInvocationId("tool").build();
    AtomicReference<String> seen = new AtomicReference<>();
    Listener<String> listener = intercept(headersFor(meta), () -> {}, seen);

    listener.onMessage("m");

    assertThat(seen.get()).isEqualTo("tool");
  }

  @Test
  public void noMetadataLeavesMdcUntouched() {
    AtomicReference<String> seen = new AtomicReference<>("unset");
    Listener<String> listener =
        intercept(
            new Metadata(),
            () -> seen.set(MDC.get(MDC_TOOL_INVOCATION_ID)),
            new AtomicReference<>());

    listener.onHalfClose();

    assertThat(seen.get()).isNull();
  }
}
