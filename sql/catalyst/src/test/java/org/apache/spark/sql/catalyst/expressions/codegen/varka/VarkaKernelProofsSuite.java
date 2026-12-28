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
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.lang.classfile.ClassFile;
import java.lang.classfile.ClassTransform;
import java.lang.classfile.Opcode;
import java.lang.classfile.instruction.OperatorInstruction;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaKernelProofs.Kernel;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaLeafNodes.ColumnRef;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaIntNodes.IntArith;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.IntOp;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.LaneType;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorIR.Overflow;

/**
 * The walk of each kernel of {@link VarkaKernelProofs} (VARKA-684 part 4). It fails in a Build
 * when an emitter change brings a call or an instruction the walk does not know, and proves
 * nothing: it writes the proof files, one a kernel and width, and then {@code kernels.txt}, the
 * list of them, for
 * {@code xargs dev/varka_prove.sh --solver both < target/varka-kernel-proofs/kernels.txt}.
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
    // A file of an earlier run proves a kernel that is no more. So those go first, the new
    // ones come once every kernel is walked, and the list of them comes last. The rules' files,
    // which another suite writes here, stay.
    Path listed = out.resolve("kernels.txt");
    Files.deleteIfExists(listed);
    try (var files = Files.newDirectoryStream(out, "*.smt2")) {
      for (Path old : files) {
        if (!Set.of("terms.smt2", "rules.smt2").contains(old.getFileName().toString())) {
          Files.delete(old);
        }
      }
    }
    var proofs = new LinkedHashMap<Path, String>();
    for (Kernel k : VarkaKernelProofs.KERNELS) {
      String proof = k.proof(k.emit());
      for (String part : List.of("runDense", "runMasked", "loopDense0", "loopMasked0",
          "epilogueDense0", "epilogueMasked0")) {
        assertTrue(proof.contains("(echo \"" + part + " path 0: some batch takes the path"),
            k.name() + " has no path of " + part);
      }
      assertNull(proofs.put(out.resolve(k.name() + ".smt2"), proof), "two kernels " + k.name());
    }
    for (var proof : proofs.entrySet()) {
      Files.writeString(proof.getKey(), proof.getValue());
    }
    Files.write(listed, proofs.keySet().stream()
        .map(p -> "target/varka-kernel-proofs/" + p.getFileName()).toList());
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

  @Test
  @Tag(VarkaSuite.PINS_DEFAULTS)
  @DisplayName("a long read as an int, or an int as a long, stops the walk")
  void anotherWidth() {
    Kernel add = VarkaKernelProofs.KERNELS.get(0);
    // Neither class verifies, so neither has stack maps, and the parser finds the branches'
    // targets without them only in a class of a version before them.
    for (Opcode wrong : List.of(Opcode.I2L, Opcode.IADD)) {
      byte[] bytes = ClassFile.of(ClassFile.StackMapsOption.DROP_STACK_MAPS).transformClass(
          ClassFile.of().parse(add.emit()), ClassTransform.transformingMethodBodies((code, e) -> {
            if (!(e instanceof OperatorInstruction o) || o.opcode() != Opcode.LMUL) {
              code.with(e);
            } else if (wrong == Opcode.I2L) {
              code.with(e).i2l();
            } else {
              code.iadd();
            }
          }).andThen(ClassTransform.endHandler(c -> c.withVersion(ClassFile.JAVA_5_VERSION, 0))));
      var e = assertThrows(IllegalArgumentException.class, () -> add.proof(bytes));
      assertTrue(e.getMessage().contains("where a number of 32 bits is read"), e.getMessage());
    }
  }
}
