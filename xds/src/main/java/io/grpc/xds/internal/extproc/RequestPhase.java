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
 * Forward-only progress of the client-to-server (request) direction of the external processing
 * protocol. Phases may be skipped (e.g. when request headers are not sent to the external
 * processor) but never move backwards.
 */
public enum RequestPhase {
  /** No request event has been exchanged with the external processor yet. */
  IDLE,
  /** {@code request_headers} has been sent to the external processor. */
  HEADERS_SENT,
  /** The {@code request_headers} response has been received from the external processor. */
  HEADERS_RECEIVED,
  /** An end-of-stream {@code request_body} response has been received. */
  END_OF_STREAM_RECEIVED
}
