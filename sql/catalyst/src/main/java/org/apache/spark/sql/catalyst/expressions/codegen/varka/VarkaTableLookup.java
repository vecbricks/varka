/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * contributor license agreements.  See the NOTICE file distributed with
 * this work for additional information regarding copyright ownership.
 * The ASF licenses this file to You under the Apache License, Version 2.0
 * (the "License"); you may not use this file except in compliance with
 * the License.  You may obtain a copy of the License at
 *
 *    http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.apache.spark.sql.catalyst.expressions.codegen.varka;

import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaEmitOptions.TableLookupForm;

/**
 * Which form a {@link VarkaMathNodes.TableLookup} is lowered to: the Vector API's gather or one
 * scalar load a lane. The one place the choice is made, so that the kernel plan's refusal, the
 * emitter and the benchmark agree on it.
 *
 * <p>The rule is the cost model's for this node, set from the committed benchmark ({@code
 * VarkaTableLookupBenchmark}, VARKA-772 section 9): the gather costs a spill of the index
 * vector to an {@code int[]} and a reload of it, and the loads cost one extract and one load a
 * lane. On the EPYC 7763 (AVX2) and 9V45 the gather beats the loads by 1.1 to 1.5 times at 256
 * bits and, by best time, 1.3 to 1.7 times at 512 bits, and loses by about 30 times at 128 bits
 * (two lanes), so the gather is taken at {@link #GATHER_MIN_LANES} lanes or more, on a host
 * whose vector instruction set has a hardware gather, and the loads below, and where the lane
 * count is not baked, which the loads' unrolling needs.
 */
final class VarkaTableLookup {

  private VarkaTableLookup() {}

  /** The fewest 64-bit lanes at which AUTO takes the gather: 256 bits. */
  static final int GATHER_MIN_LANES = 4;

  /** The least {@code useAVX} level whose hosts have a hardware gather. */
  static final int GATHER_MIN_AVX = 2;

  /**
   * Whether the kernel's lookups gather: forced by the option, or where {@link #gatherPays}.
   * {@code lanes} is the kernel's baked lane count, 0 where it is not baked.
   */
  static boolean gather(VarkaEmitOptions options, int lanes) {
    return switch (options.tableLookup()) {
      case GATHER -> true;
      case LANES -> false;
      case AUTO -> lanes == 0 || gatherPays(options.useAVX(), lanes);
    };
  }

  /** The cost rule: a hardware gather is there and the vector is wide enough to repay the spill. */
  static boolean gatherPays(int useAVX, int lanes) {
    boolean hardwareGather = useAVX == VarkaEmitOptions.USE_AVX_UNKNOWN
        || useAVX >= GATHER_MIN_AVX;
    return hardwareGather && lanes >= GATHER_MIN_LANES;
  }

  /** The form, for the benchmark's labels. */
  static TableLookupForm form(VarkaEmitOptions options, int lanes) {
    return gather(options, lanes) ? TableLookupForm.GATHER : TableLookupForm.LANES;
  }
}
