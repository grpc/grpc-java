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

package io.grpc.autosharding;

import static com.google.common.base.Preconditions.checkNotNull;

import com.google.cloud.autosharding.v1.AssignmentChunk;
import com.google.cloud.autosharding.v1.EndpointState;
import com.google.cloud.autosharding.v1.PerSliceEndpointState;
import com.google.cloud.autosharding.v1.SliceAssignment;
import com.google.common.base.Joiner;
import com.google.common.collect.ImmutableList;
import com.google.common.primitives.UnsignedBytes;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import javax.annotation.Nullable;

/**
 * Combines the {@link AssignmentChunk} messages of a single logical assignment into a sorted,
 * contiguous and gap-free {@link Assignment}, following gRFC A119, "Handling assignments from the
 * Autosharding server".
 *
 * <p>A slice is dropped if either key is longer than 512 bytes, its start key is not below its
 * end key, it references an endpoint index that is out of range, or it overlaps another slice. A
 * dropped slice leaves a gap instead of invalidating the assignment, and gaps are filled with
 * slices that have no endpoints.
 */
final class AssignmentParser {

  /** The outcome of parsing one logical assignment. */
  static final class Result {
    /** The assignment to hand to the LB policy, or null if no usable slice remained. */
    @Nullable final Assignment assignment;

    /**
     * Counts the dropped slices by reason and the gaps they left, or says that no slice was
     * received at all, for the {@code error_message} of an {@code AssignmentAck}. Null when every
     * slice was usable and they left no gaps.
     */
    @Nullable final String errorMessage;

    private Result(@Nullable Assignment assignment, @Nullable String errorMessage) {
      this.assignment = assignment;
      this.errorMessage = errorMessage;
    }
  }

  /**
   * The limit on slice keys, from {@code autosharding.proto}: "Will be at most 512 bytes". A slice
   * with a longer key is dropped.
   */
  private static final int MAX_KEY_BYTES = 512;

  private static final Comparator<byte[]> UNSIGNED_BYTES_COMPARATOR =
      UnsignedBytes.lexicographicalComparator();
  private static final byte[] EMPTY_BYTES = new byte[0];

  private AssignmentParser() {}

  /**
   * Parses and validates the buffered chunks of a single logical assignment.
   *
   * @param chunks the chunks received since the last {@code AssignmentMetadata}, in the order
   *     they were received
   */
  static Result parse(List<AssignmentChunk> chunks) {
    checkNotNull(chunks, "chunks");

    ImmutableList<String> endpointNames = combineEndpointNames(chunks);
    Problems problems = new Problems();
    List<Assignment.Slice> slices = combineSlices(chunks, endpointNames.size(), problems);

    slices.sort(Assignment.Slice.START_KEY_ORDER);
    slices = dropOverlaps(slices, problems);

    if (slices.isEmpty()) {
      String summary = problems.summary();
      return new Result(null, summary != null ? summary : "no slice assignments received");
    }
    List<Assignment.Slice> filled = fillGaps(slices, problems);
    return new Result(new Assignment(filled, endpointNames), problems.summary());
  }

  /**
   * Concatenates the endpoint names across all chunks, in chunk order. Slice endpoint indices
   * are defined against this combined list.
   */
  private static ImmutableList<String> combineEndpointNames(List<AssignmentChunk> chunks) {
    ImmutableList.Builder<String> names = ImmutableList.builder();
    for (AssignmentChunk chunk : chunks) {
      for (EndpointState endpointState : chunk.getEndpointsList()) {
        names.add(endpointState.getEndpoint());
      }
    }
    return names.build();
  }

  /**
   * Concatenates the slice assignments across all chunks, dropping any with a key longer than 512
   * bytes, a start key not below its end key, or an out-of-range endpoint index. Slice assignments
   * may appear in any order across chunks.
   *
   * @param problems counts the slices dropped, by reason
   */
  private static List<Assignment.Slice> combineSlices(
      List<AssignmentChunk> chunks, int endpointCount, Problems problems) {
    List<Assignment.Slice> slices = new ArrayList<>();
    for (AssignmentChunk chunk : chunks) {
      for (SliceAssignment sliceAssignment : chunk.getSliceAssignmentsList()) {
        // An unset slice reads as ["", inf), the whole keyspace.
        com.google.cloud.autosharding.v1.Slice slice = sliceAssignment.getSlice();
        byte[] startKey = slice.getStartKey().toByteArray();
        byte[] endKey = slice.hasEndKey() ? slice.getEndKey().toByteArray() : null;

        if (startKey.length > MAX_KEY_BYTES) {
          problems.longStartKey++;
          continue;
        }
        if (endKey != null && endKey.length > MAX_KEY_BYTES) {
          problems.longEndKey++;
          continue;
        }

        // end_key is exclusive, so a slice covers keys only if start_key < end_key. [k, k) is
        // empty rather than the single key k: a server assigning one key sends an end_key of k
        // with a trailing 0x00. A slice that covers nothing cannot leave a gap when dropped.
        if (endKey != null && UNSIGNED_BYTES_COMPARATOR.compare(startKey, endKey) >= 0) {
          problems.startKeyNotLessThanEndKey++;
          continue;
        }

        List<Integer> endpoints = new ArrayList<>(sliceAssignment.getEndpointsCount());
        boolean indexOutOfRange = false;
        for (PerSliceEndpointState perSlice : sliceAssignment.getEndpointsList()) {
          int index = perSlice.getEndpointIndex();
          if (index < 0 || index >= endpointCount) {
            indexOutOfRange = true;
            break;
          }
          endpoints.add(index);
        }
        if (indexOutOfRange) {
          problems.invalidEndpointIndex++;
          continue;
        }
        // No endpoints means the server deliberately left the range unassigned, so it must not
        // fall back either.
        slices.add(new Assignment.Slice(startKey, endKey, endpoints, endpoints.isEmpty()));
      }
    }
    return slices;
  }

  /**
   * Returns the slices of {@code slicesByStartKey} that overlap no other slice.
   *
   * <p>When slices overlap, every one of them is dropped. The server has told us two different
   * things about the same key and there is no basis for preferring either, so the keys they cover
   * become a gap.
   *
   * @param slicesByStartKey slices in ascending {@code startKey} order
   * @param problems counts the slices dropped
   */
  private static List<Assignment.Slice> dropOverlaps(
      List<Assignment.Slice> slicesByStartKey, Problems problems) {
    List<Assignment.Slice> nonOverlapping = new ArrayList<>(slicesByStartKey.size());
    int index = 0;
    while (index < slicesByStartKey.size()) {
      // Extend a run of slices for as long as the keys covered so far reach into the next one.
      // Every slice that joins overlaps some earlier member, and the first two overlap directly,
      // so a run longer than one slice consists entirely of slices that overlap something.
      byte[] runEndKey = slicesByStartKey.get(index).getEndKey();
      int end = index + 1;
      while (end < slicesByStartKey.size()
          && reaches(runEndKey, slicesByStartKey.get(end).getStartKey())) {
        byte[] endKey = slicesByStartKey.get(end).getEndKey();
        // A run that already reaches infinity cannot be extended any further.
        if (runEndKey != null
            && (endKey == null || UNSIGNED_BYTES_COMPARATOR.compare(endKey, runEndKey) > 0)) {
          runEndKey = endKey;
        }
        end++;
      }

      if (end - index == 1) {
        nonOverlapping.add(slicesByStartKey.get(index));
      } else {
        problems.overlapping += end - index;
      }
      index = end;
    }
    return nonOverlapping;
  }

  /**
   * Returns whether a range ending at {@code endKey}, or at infinity when it is null, extends
   * past {@code startKey}.
   */
  private static boolean reaches(@Nullable byte[] endKey, byte[] startKey) {
    return endKey == null || UNSIGNED_BYTES_COMPARATOR.compare(endKey, startKey) > 0;
  }

  /**
   * Returns a contiguous list of slices covering {@code ["", inf)}, inserting endpoint-less
   * slices wherever the sorted input leaves a gap. Those slices may fall back: only a range the
   * server itself assigned no endpoints disables fallback.
   *
   * @param slicesByStartKey slices in ascending {@code startKey} order, none overlapping
   * @param problems counts the gaps
   */
  private static List<Assignment.Slice> fillGaps(
      List<Assignment.Slice> slicesByStartKey, Problems problems) {
    List<Assignment.Slice> filled = new ArrayList<>(slicesByStartKey.size() + 1);
    // Exclusive upper bound of the key range covered so far; null once infinity is reached.
    byte[] cursor = EMPTY_BYTES;
    for (Assignment.Slice slice : slicesByStartKey) {
      if (UNSIGNED_BYTES_COMPARATOR.compare(cursor, slice.getStartKey()) < 0) {
        problems.gaps++;
        filled.add(new Assignment.Slice(cursor, slice.getStartKey(), ImmutableList.of()));
      }
      filled.add(slice);
      cursor = slice.getEndKey();
    }
    if (cursor != null) {
      problems.gaps++;
      filled.add(new Assignment.Slice(cursor, null, ImmutableList.of()));
    }
    return filled;
  }

  /** How many slices were dropped for each reason, and how many gaps the rest left. */
  private static final class Problems {
    int longStartKey;
    int longEndKey;
    int startKeyNotLessThanEndKey;
    int invalidEndpointIndex;
    int overlapping;
    int gaps;

    /**
     * Returns one message listing the counts that are not zero, or null if all are. The wording
     * is shared with the other gRPC languages, so the sharding service gets the same message from
     * every client.
     */
    @Nullable
    String summary() {
      List<String> parts = new ArrayList<>();
      if (longStartKey > 0) {
        parts.add(
            longStartKey + " slice(s) with start_key longer than " + MAX_KEY_BYTES + " bytes");
      }
      if (longEndKey > 0) {
        parts.add(longEndKey + " slice(s) with end_key longer than " + MAX_KEY_BYTES + " bytes");
      }
      if (startKeyNotLessThanEndKey > 0) {
        parts.add(startKeyNotLessThanEndKey + " slice(s) with start_key >= end_key");
      }
      if (invalidEndpointIndex > 0) {
        parts.add(invalidEndpointIndex + " slice(s) with invalid endpoint indices");
      }
      if (overlapping > 0) {
        parts.add(overlapping + " overlapping slices");
      }
      if (gaps > 0) {
        parts.add("encountered " + gaps + " gap(s) in the assignment");
      }
      return parts.isEmpty() ? null : Joiner.on("; ").join(parts);
    }
  }
}
