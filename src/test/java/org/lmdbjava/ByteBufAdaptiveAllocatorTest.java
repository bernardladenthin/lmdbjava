/*
 * Copyright © 2016-2025 The LmdbJava Open Source Project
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
package org.lmdbjava;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.lmdbjava.DbiFlags.MDB_CREATE;

import io.netty.buffer.AdaptiveByteBufAllocator;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufAllocator;
import io.netty.buffer.PooledByteBufAllocator;
import java.nio.file.Path;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Spike (#261): observe how Netty 4.2's adaptive allocator interacts with {@link
 * ByteBufProxy#PROXY_NETTY}. Not a final test — used to pin down the actual failure mode.
 */
final class ByteBufAdaptiveAllocatorTest {

  private static final String VALUE = "Hello World";

  private TempDir tempDir;

  @BeforeEach
  void beforeEach() {
    tempDir = new TempDir();
  }

  @AfterEach
  void afterEach() {
    tempDir.cleanup();
  }

  /** Print the concrete buffer classes each allocator produces on the running Netty version. */
  @Test
  void showBufferClasses() {
    final String pooled = PooledByteBufAllocator.DEFAULT.directBuffer(16).getClass().getName();
    final String adaptive = new AdaptiveByteBufAllocator().directBuffer(16).getClass().getName();
    final String dflt = ByteBufAllocator.DEFAULT.directBuffer(16).getClass().getName();
    System.out.println("[#261] PooledByteBufAllocator.DEFAULT -> " + pooled);
    System.out.println("[#261] new AdaptiveByteBufAllocator() -> " + adaptive);
    System.out.println("[#261] ByteBufAllocator.DEFAULT       -> " + dflt);
  }

  /**
   * The crux for any adaptive support: the proxy's zero-copy {@code out()} overwrites a settable
   * {@code memoryAddress} field ({@code PooledUnsafeDirectByteBuf}). {@code AdaptiveByteBuf} has no
   * such field — its {@code memoryAddress()} is computed as {@code rootParent().memoryAddress() +
   * startIndex} — so the same trick cannot target it; an adaptive-aware {@code out()} would need a
   * different mechanism built on {@code rootParent}/{@code startIndex}/{@code length}.
   */
  @Test
  void zeroCopyFieldSwap_cannotTargetAdaptiveByteBuf() throws Exception {
    final Class<?> adaptive =
        Class.forName("io.netty.buffer.AdaptivePoolingAllocator$AdaptiveByteBuf");
    // The proxy relies on a settable "memoryAddress" field; AdaptiveByteBuf has none.
    assertThatThrownBy(
            () ->
                ByteBufProxy.findField(
                    "io.netty.buffer.AdaptivePoolingAllocator$AdaptiveByteBuf", "memoryAddress"))
        .isInstanceOf(LmdbException.class);
    // Print the fields an adaptive-aware out() would actually have to work with.
    for (Class<?> c = adaptive; c != null && c != Object.class; c = c.getSuperclass()) {
      for (final java.lang.reflect.Field f : c.getDeclaredFields()) {
        if (!java.lang.reflect.Modifier.isStatic(f.getModifiers())) {
          System.out.println(
              "[#261] " + c.getSimpleName() + "." + f.getName() + " : " + f.getType().getName());
        }
      }
    }
  }

  /**
   * Probe: for each way a user might allocate a buffer, report class / isDirect / hasMemoryAddress
   * and whether a {@code put} through PROXY_NETTY succeeds. This pins down exactly which adaptive
   * buffers break lmdbjava's {@code in()} (which calls {@code buffer.memoryAddress()}).
   */
  @Test
  void probe_whichBuffersBreakPut() {
    final AdaptiveByteBufAllocator adaptive = new AdaptiveByteBufAllocator();
    probe("pooled.directBuffer", () -> PooledByteBufAllocator.DEFAULT.directBuffer(64));
    probe("adaptive.directBuffer", () -> adaptive.directBuffer(64));
    probe("adaptive.buffer", () -> adaptive.buffer(64));
    probe("adaptive.heapBuffer", () -> adaptive.heapBuffer(64));
    probe("ByteBufAllocator.DEFAULT.buffer", () -> ByteBufAllocator.DEFAULT.buffer(64));
    probe("ByteBufAllocator.DEFAULT.directBuffer", () -> ByteBufAllocator.DEFAULT.directBuffer(64));
  }

  private void probe(final String label, final java.util.function.Supplier<ByteBuf> allocator) {
    final StringBuilder out = new StringBuilder("[#261] ").append(String.format("%-38s", label));
    ByteBuf value = null;
    ByteBuf key = null;
    final Path dir = tempDir.createTempDir();
    try (Env<ByteBuf> env =
        Env.create(ByteBufProxy.PROXY_NETTY).setMapSize(10_485_760).setMaxDbs(1).open(dir)) {
      final Dbi<ByteBuf> db =
          env.createDbi().setDbName("db").withDefaultComparator().addDbiFlag(MDB_CREATE).open();
      value = allocator.get();
      key = PooledByteBufAllocator.DEFAULT.directBuffer(env.getMaxKeySize());
      out.append(" class=").append(value.getClass().getSimpleName());
      out.append(" isDirect=").append(value.isDirect());
      out.append(" hasMemAddr=").append(value.hasMemoryAddress());
      key.writeCharSequence("greeting", UTF_8);
      value.writeCharSequence(VALUE, UTF_8);
      db.put(key, value);
      out.append(" | PUT OK");
    } catch (final Throwable t) {
      out.append(" | PUT FAILED -> ")
          .append(t.getClass().getName())
          .append(": ")
          .append(t.getMessage());
    } finally {
      if (key != null && key.refCnt() > 0) {
        key.release();
      }
      if (value != null && value.refCnt() > 0) {
        value.release();
      }
    }
    System.out.println(out);
  }

  /** Round-trip a value using adaptive-allocated user buffers through PROXY_NETTY. */
  @Test
  void putGet_withAdaptiveUserBuffers() {
    final ByteBufAllocator adaptive = new AdaptiveByteBufAllocator();
    final Path dir = tempDir.createTempDir();
    try (Env<ByteBuf> env =
        Env.create(ByteBufProxy.PROXY_NETTY).setMapSize(10_485_760).setMaxDbs(1).open(dir)) {
      final Dbi<ByteBuf> db =
          env.createDbi().setDbName("db").withDefaultComparator().addDbiFlag(MDB_CREATE).open();
      final ByteBuf key = adaptive.directBuffer(env.getMaxKeySize());
      final ByteBuf value = adaptive.directBuffer(64);
      try {
        key.writeCharSequence("greeting", UTF_8);
        value.writeCharSequence(VALUE, UTF_8);
        db.put(key, value);
        try (Txn<ByteBuf> txn = env.txnRead()) {
          final ByteBuf found = db.get(txn, key);
          assertThat(found).isNotNull();
          final byte[] got = new byte[found.readableBytes()];
          found.getBytes(found.readerIndex(), got);
          assertThat(got).isEqualTo(VALUE.getBytes(UTF_8));
        }
      } finally {
        key.release();
        value.release();
      }
    }
  }
}
