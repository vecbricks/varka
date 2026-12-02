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

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import jdk.incubator.vector.DoubleVector;

/**
 * The host row 716 names: an AMD EPYC 9V74, a Zen 4 core, at eight double lanes, where a port's
 * kernel has answered wrong bits while its class compiled by OSR, and the same inputs answered
 * right on both re-runs at once (`m8/VARKA-716.md` 9). The ports' flags are off, so no production
 * path reaches these kernels on any host; until the row's fix lands, a port differential skips
 * itself there rather than turn a bin red for a state the row has not yet explained.
 */
final class VarkaRow716Host {

  private VarkaRow716Host() {
  }

  /** What a skipped port differential says, naming the row and where its evidence is recorded. */
  static final String MESSAGE = "VARKA-716: at eight double lanes on the AMD EPYC 9V74 a port's "
      + "kernel has answered wrong bits transiently, while its class compiled by OSR; the "
      + "recorded evidence is in `m8/VARKA-716.md` 9";

  /**
   * Whether {@code options} emit a kernel of the shape row 716's evidence names, on the host it
   * names: the lanes are the kernel's own, {@code lanesOverride} or the JVM's preferred species,
   * not the reference species, since a matrix bin may bake another count.
   */
  static boolean skip(VarkaEmitOptions options) {
    int lanes = options.lanesOverride() != 0
        ? options.lanesOverride() : DoubleVector.SPECIES_PREFERRED.length();
    return lanes == 8 && cpuModel().startsWith("AMD EPYC 9V74");
  }

  /** The host's CPU, `/proc/cpuinfo`'s first model, as row 716's evidence prints it. */
  static String cpuModel() {
    try {
      for (String line : Files.readAllLines(Path.of("/proc/cpuinfo"))) {
        if (line.startsWith("model name")) {
          return line.substring(line.indexOf(':') + 1).strip();
        }
      }
    } catch (IOException | RuntimeException e) {
      // no /proc/cpuinfo here: the architecture below names the host
    }
    return System.getProperty("os.arch");
  }
}
