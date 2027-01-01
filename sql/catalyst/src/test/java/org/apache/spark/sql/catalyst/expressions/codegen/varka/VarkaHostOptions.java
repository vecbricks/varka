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

/**
 * The emit options a session on a host resolves by default, for the tests and benchmarks that emit
 * with no session. The unknown level of {@link VarkaEmitOptions#DEFAULTS} is not a session's: there
 * a long division by a constant converts to {@code DOUBLE} and back, for which an x86 CPU without
 * AVX512DQ has no instruction. Nor is the mask of a zone kernel's steps a session's on an x86 host
 * of two long lanes, where C2 compiles none; and such a session takes the host's form of a
 * remainder by 7.
 */
public final class VarkaHostOptions {

  private VarkaHostOptions() { }

  /** {@link VarkaEmitOptions#DEFAULTS} as a session on this JVM's host resolves them. */
  public static VarkaEmitOptions session() {
    return of(VarkaHostIsa.host());
  }

  /**
   * {@link VarkaEmitOptions#DEFAULTS} at the level of a session on {@code host}, as
   * {@code VarkaSessionEmit.resolve} in sql/core chooses it: 2 where the conversions fall back to
   * Java and the long vector is 256 bits or wider, 3 where they are instructions, and unknown
   * elsewhere. A zone kernel's steps have no mask where
   * {@link VarkaKernelPlan#twoLaneMasksFallBack(VarkaHostIsa.Reading)} holds, which reads this
   * JVM's lanes, and a remainder by 7 has the form {@link VarkaEmitOptions#hostFloorMod7} names.
   * {@code VarkaEvaluatorComponentsSuite} holds the two to one answer.
   */
  public static VarkaEmitOptions of(VarkaHostIsa.Reading host) {
    VarkaEmitOptions options = atLevel(host);
    if (VarkaKernelPlan.twoLaneMasksFallBack(host)) {
      options = options.withZoneStepMask(false);
    }
    VarkaEmitOptions.FloorMod7 floorMod7 =
        VarkaEmitOptions.hostFloorMod7(host, host.longBits());
    return floorMod7 == null ? options : options.withFloorMod7(floorMod7);
  }

  private static VarkaEmitOptions atLevel(VarkaHostIsa.Reading host) {
    if (host.conversionsFallBack()) {
      return host.longBits() >= 256
          ? VarkaEmitOptions.DEFAULTS.withUseAVX(2) : VarkaEmitOptions.DEFAULTS;
    }
    return host.conversionsAreInstructions()
        ? VarkaEmitOptions.DEFAULTS.withUseAVX(VarkaEmitOptions.AVX512_LEVEL)
        : VarkaEmitOptions.DEFAULTS;
  }
}
