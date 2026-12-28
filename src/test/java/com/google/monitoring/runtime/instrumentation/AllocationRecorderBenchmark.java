/*
 * Copyright (C) 2026 Google Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.google.monitoring.runtime.instrumentation;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.LongAdder;

/**
 * Measures how fast threads can allocate small objects while a {@link Sampler} is registered.
 *
 * <p>Run with the agent attached, for example:
 *
 * <pre>
 * bazel build //src/test/java/com/google/monitoring/runtime/instrumentation:AllocationRecorderBenchmark_deploy.jar
 * java -javaagent:path/to/allocationinstrumenteragent_deploy.jar \
 *     -cp bazel-bin/src/test/java/com/google/monitoring/runtime/instrumentation/AllocationRecorderBenchmark_deploy.jar \
 *     com.google.monitoring.runtime.instrumentation.AllocationRecorderBenchmark 1 2 4 8 16 32
 * </pre>
 *
 * <p>Each argument is a thread count. For each one, that many threads allocate instances of a few
 * classes for a fixed time after a warm-up, and the total rate is printed. Without the agent the
 * same program prints the rate of the bare allocation loop.
 */
public final class AllocationRecorderBenchmark {
  private static final long WARMUP_NANOS = 2_000_000_000L;
  private static final long MEASURE_NANOS = 5_000_000_000L;
  private static final int BATCH = 1024;

  static final class A {
    int a;
  }

  static final class B {
    long a;
    long b;
  }

  static final class C {
    Object a;
    Object b;
    Object c;
  }

  static final class D {
    long a;
    long b;
    long c;
    long d;
  }

  /** Sums the reported sizes. LongAdder keeps the sampler itself free of contention. */
  private static final LongAdder sampledBytes = new LongAdder();

  private AllocationRecorderBenchmark() {}

  public static void main(String[] args) throws Exception {
    boolean agentPresent = registerSampler();
    System.out.println("agent attached: " + agentPresent);
    System.out.println("threads  allocations/s (millions)  per thread (millions)");
    for (String arg : args.length == 0 ? new String[] {"1", "2", "4", "8", "16", "32"} : args) {
      int threads = Integer.parseInt(arg);
      run(threads, WARMUP_NANOS);
      double rate = run(threads, MEASURE_NANOS);
      System.out.printf("%7d  %24.1f  %21.2f%n", threads, rate / 1e6, rate / 1e6 / threads);
    }
    if (agentPresent && sampledBytes.sum() == 0) {
      throw new AssertionError("the sampler was never called");
    }
  }

  /** Registers the sampler if the agent is on the class path; returns whether it is. */
  private static boolean registerSampler() {
    try {
      Class.forName("com.google.monitoring.runtime.instrumentation.AllocationRecorder");
    } catch (ClassNotFoundException e) {
      return false;
    }
    Registration.register();
    return true;
  }

  /** Kept in a separate class so that the benchmark still loads without the agent. */
  private static final class Registration {
    static void register() {
      AllocationRecorder.addSampler(
          new Sampler() {
            @Override
            public void sampleAllocation(int count, String desc, Object newObj, long size) {
              sampledBytes.add(size);
            }
          });
    }
  }

  /** Returns allocations per second across all threads. */
  private static double run(int threads, final long durationNanos) throws InterruptedException {
    final CountDownLatch start = new CountDownLatch(1);
    final long[] counts = new long[threads];
    final long[] elapsed = new long[threads];
    Thread[] workers = new Thread[threads];
    for (int t = 0; t < threads; t++) {
      final int index = t;
      workers[t] =
          new Thread(
              new Runnable() {
                @Override
                public void run() {
                  // Storing into the array makes every object escape, so the JIT cannot remove
                  // the allocation when no agent is attached.
                  Object[] sink = new Object[64];
                  long count = 0;
                  try {
                    start.await();
                  } catch (InterruptedException e) {
                    return;
                  }
                  long begin = System.nanoTime();
                  long now = begin;
                  while (now - begin < durationNanos) {
                    for (int i = 0; i < BATCH; i += 4) {
                      sink[i & 63] = new A();
                      sink[(i + 1) & 63] = new B();
                      sink[(i + 2) & 63] = new C();
                      sink[(i + 3) & 63] = new D();
                    }
                    count += BATCH;
                    now = System.nanoTime();
                  }
                  counts[index] = count;
                  elapsed[index] = now - begin;
                }
              });
      workers[t].start();
    }
    start.countDown();
    double rate = 0;
    for (int t = 0; t < threads; t++) {
      workers[t].join();
      rate += counts[t] * 1e9 / elapsed[t];
    }
    return rate;
  }
}
