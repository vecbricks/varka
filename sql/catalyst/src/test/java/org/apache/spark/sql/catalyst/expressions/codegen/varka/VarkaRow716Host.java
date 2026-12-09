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

/**
 * The host row 716 names: an AMD EPYC 9V74, a Zen 4 core, where a port's kernel has answered
 * wrong bits while its class compiled by OSR, with the same inputs right on both re-runs at once
 * (`m8/VARKA-716.md` 9). The evidence block a differential prints on a mismatch names its CPU
 * through {@link #cpuModel}, so a run can be placed on that host; the differentials themselves
 * run on every host.
 */
final class VarkaRow716Host {

  private VarkaRow716Host() {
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
