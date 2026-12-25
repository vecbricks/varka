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
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodInsnNode;

import scala.jdk.javaapi.CollectionConverters;

/**
 * No emitted kernel hands a vector, a mask or a shuffle to a method outside the Vector API, or
 * declares a method that takes or returns one (VARKA-781, part 3). C2 always inlines the Vector
 * API's own methods, and any other method only while it judges the call worth it: a call that
 * seldom ran, or a method over its size limits, is left a call, and then each vector it takes or
 * returns is an object on the heap, on every iteration of the loop. The answers stay right, and a
 * benchmark of one shape need not show it, so this suite reads the bytes instead.
 *
 * <p>It scans every coverage row's kernel, compiled and emitted under this JVM's configuration: the
 * defaults in a plain run, and each option's value in the option matrix. The compiler takes the
 * configuration too, since it and not the emitter reads a math port's flag.
 */
@VarkaSuite
public final class VarkaVectorCallSuite {

  private static final String VECTOR_API = "jdk/incubator/vector/";
  /** What names a kind of vector and holds no lanes, so a call may pass it. */
  private static final Set<String> NO_LANES =
      Set.of("VectorSpecies", "VectorShape", "VectorOperators");
  private static final AtomicInteger CLASSES = new AtomicInteger();

  private static boolean holdsLanes(Type type) {
    Type element = type.getSort() == Type.ARRAY ? type.getElementType() : type;
    if (element.getSort() != Type.OBJECT || !element.getInternalName().startsWith(VECTOR_API)) {
      return false;
    }
    String name = element.getInternalName().substring(VECTOR_API.length());
    return !NO_LANES.contains(name.split("\\$", 2)[0]);
  }

  private static boolean passesLanes(String descriptor) {
    return holdsLanes(Type.getReturnType(descriptor))
        || Stream.of(Type.getArgumentTypes(descriptor)).anyMatch(VarkaVectorCallSuite::holdsLanes);
  }

  /** The methods of a class that take or return lanes, and its calls of others' that do. */
  private static List<String> found(byte[] bytes) {
    var node = new ClassNode();
    new ClassReader(bytes).accept(node, ClassReader.SKIP_FRAMES);
    var out = new ArrayList<String>();
    for (var m : node.methods) {
      if (passesLanes(m.desc)) {
        out.add("declares " + m.name + m.desc);
      }
      for (AbstractInsnNode insn : m.instructions) {
        if (insn instanceof MethodInsnNode call && !call.owner.startsWith(VECTOR_API)
            && passesLanes(call.desc)) {
          out.add(m.name + " calls " + call.owner + "." + call.name + call.desc);
        }
      }
    }
    return out;
  }

  @Test
  @DisplayName("no kernel passes a vector to a method that C2 may leave a call")
  void noKernelPassesAVector() {
    String home = System.getProperty("spark.test.home", System.getenv("SPARK_HOME"));
    assertTrue(home != null, "spark.test.home or SPARK_HOME is not set.");
    int kernels = 0;
    var all = new ArrayList<String>();
    for (var entry : CollectionConverters.asJava(
        VarkaWidthAuditShapes.all(new File(home, "sql/varka/coverage.json"),
            VarkaMatrixRuns.BASE))) {
      if (!(entry instanceof VarkaWidthAuditShapes.Shape s)) {
        continue;
      }
      var roots = CollectionConverters.asJava(s.roots());
      if (VarkaKernelPlan.of(roots, VarkaMatrixRuns.BASE).refusal().isPresent()) {
        continue;
      }
      byte[] bytes;
      try {
        bytes = VarkaLoopEmitter.emit("org.apache.spark.sql.varka.execution.VarkaVectorCallScan"
            + CLASSES.incrementAndGet(), roots, s.numInputs(), s.numLiterals(), null, null,
            VarkaMatrixRuns.BASE);
      } catch (VarkaEmitDeclined d) {
        continue;
      } catch (IllegalArgumentException e) {
        // An option of the matrix can cap a chain or a method below what a coverage row needs, and
        // then the row has no kernel to scan, as in VarkaMaskOfWordSuite.
        String message = String.valueOf(e.getMessage());
        if (message.contains("chain deeper than MAX_CHAIN_DEPTH=")
            || message.contains("more than MAX_FUSED_NODES=")) {
          continue;
        }
        throw e;
      }
      kernels++;
      found(bytes).forEach(f -> all.add(s.name() + ": " + f));
    }
    assertTrue(kernels > 200, "only " + kernels + " coverage rows were scanned");
    assertTrue(all.isEmpty(), "vectors passed outside the Vector API:\n  "
        + String.join("\n  ", all));
  }

  /**
   * The scan on a class that does what no kernel may: {@code VarkaMaskFromWord} returns masks, and
   * its {@code ofDouble} calls its {@code ofLong}.
   */
  @Test
  @DisplayName("the scan finds a method that returns a mask, and a call of it")
  void theScanFindsBoth() throws IOException {
    String name = Type.getInternalName(VarkaMaskFromWord.class);
    try (var in = VarkaMaskFromWord.class.getResourceAsStream("VarkaMaskFromWord.class")) {
      var found = found(in.readAllBytes());
      String takesSpecies = "(Ljdk/incubator/vector/VectorSpecies;J)";
      String mask = "Ljdk/incubator/vector/VectorMask;";
      assertEquals(1, found.stream()
          .filter(f -> f.equals("declares ofLong" + takesSpecies + mask)).count(), "" + found);
      assertTrue(found.contains(
          "ofDouble calls " + name + ".ofLong" + takesSpecies + mask), "" + found);
    }
    assertTrue(passesLanes("(Ljdk/incubator/vector/LongVector;[J)V"));
    assertTrue(passesLanes("([Ljdk/incubator/vector/IntVector;)V"));
    assertTrue(!passesLanes("(Ljdk/incubator/vector/VectorSpecies;J)V"));
    assertTrue(!passesLanes("(Ljdk/incubator/vector/VectorOperators$Binary;)V"));
  }
}
