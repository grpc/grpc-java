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

package io.grpc.xds.internal.extproc;

/**
 * Forward-only progress of the server-to-client (response) direction of the external processing
 * protocol. Phases may be skipped (e.g. when response headers are not sent to the external
 * processor) but never move backwards. Response trailers are only sent once the response headers
 * response (if any) has been received, so the phases are strictly ordered.
 */
public enum ResponsePhase {
  /** No response event has been exchanged with the external processor yet. */
  IDLE,
  /** {@code response_headers} has been sent to the external processor. */
  HEADERS_SENT,
  /** The {@code response_headers} response has been received from the external processor. */
  HEADERS_RECEIVED,
  /** {@code response_trailers} has been sent to the external processor. */
  TRAILERS_SENT
}
