// Copyright 2026 The Bazel Authors. All rights reserved.
//
// Licensed under the Apache License, Version 2.0 (the "License");
// you may not use this file except in compliance with the License.
// You may obtain a copy of the License at
//
//    http://www.apache.org/licenses/LICENSE-2.0
//
// Unless required by applicable law or agreed to in writing, software
// distributed under the License is distributed on an "AS IS" BASIS,
// WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
// See the License for the specific language governing permissions and
// limitations under the License.
package com.google.devtools.build.skyframe;

import java.lang.ref.WeakReference;
import java.util.Arrays;
import java.util.Collection;
import java.util.concurrent.atomic.AtomicIntegerArray;
import java.util.concurrent.atomic.AtomicReferenceArray;

/**
 * Stores long sequences of SkyKeys and group markers. For example, two targets often depend on many
 * of the same artifacts, and those artifacts acquire similar reverse dependencies.
 *
 * <p>A repeated run of entries occupies a single slot pointing to an immutable array. Other entries
 * stay inline. Ending runs on a key's hash lets sharing resume after a difference.
 *
 * <p>Done direct deps are read-only. Like the ArrayList it replaces, a node's reverse deps can
 * still be appended to under the node's lock.
 */
final class ChunkedDeps {
  static final int MIN_DEPS = 1024;
  private static final int MIN_CHUNK = 16;
  private static final int MAX_CHUNK = 512;

  // Bound the cache independently of graph size. A miss, eviction, hash collision or race
  // can only affect how much we share.
  private static final int SLOTS = 1 << 16;
  private static final AtomicIntegerArray seen = new AtomicIntegerArray(SLOTS);
  private static final AtomicReferenceArray<WeakReference<Object[]>> recent =
      new AtomicReferenceArray<>(SLOTS);

  private Object[] data;
  private int used;
  private int size;
  private int length;
  private int hash;

  /** Leaves large direct dep lists flat when few entries repeat. Takes ownership of the array. */
  static Object packDirectDeps(Object[] owned) {
    var deps = new ChunkedDeps(owned);
    return deps.size == deps.used ? owned : deps;
  }

  ChunkedDeps(Collection<SkyKey> reverseDeps) {
    this(reverseDeps.toArray());
  }

  // The owned array can hold SkyKeys and Integer group markers, so a chunk (Object[])
  // is always distinguishable from a single entry.
  private ChunkedDeps(Object[] owned) {
    // Compact in place. Appending never writes past the element being read.
    data = owned;
    for (Object dep : owned) {
      append(dep);
    }
    if (used < data.length) {
      if (size - used < size / 8) {
        // For example, two nodes might share only their initial package dependencies.
        // Restore the array in place instead of allocating an almost equally large one.
        expand(data);
        used = size;
      } else {
        data = Arrays.copyOf(data, used);
      }
    }
  }

  void add(SkyKey dep) {
    if (used == data.length) {
      data = Arrays.copyOf(data, (int) Math.min(Integer.MAX_VALUE, used + used / 4L + 1));
    }
    int oldEnd = used;
    append(dep);
    if (used <= oldEnd) {
      Arrays.fill(data, used, oldEnd + 1, null);
    }
  }

  private void append(Object dep) {
    data[used++] = dep;
    size++;
    int h = dep.hashCode();
    hash = 31 * hash + h;
    length++;
    // Past the minimum length, select roughly one key in 64.
    if (length == MAX_CHUNK || (length >= MIN_CHUNK && (h * 0x9e3779b9 >>> 26) == 0)) {
      endChunk();
      length = 0;
      hash = 0;
    }
  }

  private void endChunk() {
    int slot = (hash ^ (hash >>> 16)) & (SLOTS - 1);
    if (seen.get(slot) != hash) {
      // Leave a novel chunk inline. Only record its hash for the next occurrence.
      seen.set(slot, hash);
      return;
    }
    int chunkStart = used - length;
    var ref = recent.get(slot);
    Object[] chunk = ref == null ? null : ref.get();
    if (chunk == null || !matches(chunk, chunkStart)) {
      chunk = Arrays.copyOfRange(data, chunkStart, used);
      recent.set(slot, new WeakReference<>(chunk));
    }
    data[chunkStart] = chunk;
    used = chunkStart + 1;
  }

  private boolean matches(Object[] chunk, int start) {
    if (chunk.length != length) {
      return false;
    }
    for (int i = 0; i < chunk.length; i++) {
      if (chunk[i] != data[start + i]) {
        return false;
      }
    }
    return true;
  }

  int size() {
    return size;
  }

  <T> T[] expand(T[] result) {
    Object[] out = result;
    // Read backwards to allow expansion into the original array.
    int dest = size;
    for (int i = used - 1; i >= 0; i--) {
      if (data[i] instanceof Object[] chunk) {
        dest -= chunk.length;
        System.arraycopy(chunk, 0, result, dest, chunk.length);
      } else {
        out[--dest] = data[i];
      }
    }
    return result;
  }

  @Override
  public String toString() {
    return Arrays.toString(expand(new Object[size]));
  }
}
