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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaKernelProofs.Kernel;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.ColumnRef;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.IntArith;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.IntOp;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.LaneType;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.Overflow;

/**
 * The walk of each kernel of {@link VarkaKernelProofs} (VARKA-684 part 4). It fails in a Build
 * when an emitter change brings a call or an instruction the walk does not know, and proves
 * nothing: it writes the proof files, one a kernel and width, for
 * {@code dev/varka_prove.sh --solver both target/varka-kernel-proofs/<kernel>.smt2}.
 */
@VarkaSuite
public final class VarkaKernelProofsSuite {

  @Test
  @Tag(VarkaSuite.PINS_DEFAULTS)
  @DisplayName("every kernel is walked at three widths and its proof file written")
  void theProofFiles() throws IOException {
    Path out = Path.of(System.getProperty("spark.test.home", System.getenv("SPARK_HOME")),
        "target/varka-kernel-proofs");
    Files.createDirectories(out);
    for (Kernel k : VarkaKernelProofs.KERNELS) {
      String proof = k.proof(k.emit());
      for (String part : List.of("runDense", "runMasked", "loopDense0", "loopMasked0",
          "epilogueDense0", "epilogueMasked0")) {
        assertTrue(proof.contains("(echo \"" + part + " path 0: some batch takes the path"),
            k.name() + " has no path of " + part);
      }
      Files.writeString(out.resolve(k.name() + ".smt2"), proof);
    }
  }

  @Test
  @Tag(VarkaSuite.PINS_DEFAULTS)
  @DisplayName("a call with no rule stops the walk with its name")
  void anUnknownCall() {
    Kernel add = VarkaKernelProofs.KERNELS.get(0);
    var subtract = new Kernel("subtract", add.shape(), 2, 0, List.of(new IntArith(IntOp.SUB,
        Overflow.WRAP, new ColumnRef(0, LaneType.LONG), new ColumnRef(1, LaneType.LONG))));
    byte[] bytes = subtract.emit();
    var e = assertThrows(IllegalArgumentException.class, () -> subtract.proof(bytes));
    assertEquals("no rule for Vector.sub(Vector)", e.getMessage());
  }
}
