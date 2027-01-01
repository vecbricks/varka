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

import java.lang.classfile.ClassFile;
import java.lang.classfile.CodeBuilder;
import java.lang.classfile.CodeElement;
import java.lang.classfile.CodeTransform;
import java.lang.classfile.Instruction;
import java.lang.classfile.MethodModel;
import java.lang.classfile.MethodTransform;
import java.lang.classfile.Opcode;
import java.lang.classfile.TypeKind;
import java.lang.classfile.instruction.ConstantInstruction;
import java.lang.classfile.instruction.FieldInstruction;
import java.lang.classfile.instruction.InvokeInstruction;
import java.lang.classfile.instruction.LoadInstruction;
import java.lang.classfile.instruction.OperatorInstruction;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.IntPredicate;
import java.util.function.ToIntFunction;
import java.util.stream.IntStream;

import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaKernelProofs.Kernel;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaKernelWalk.Check;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaTerm.Script;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorRules.Shape;

/**
 * Faults planted in the bytecode of the kernels of {@link VarkaKernelProofs}, to show that each
 * kernel's proof can fail (VARKA-684 part 4). Each fault is made at one place of a method, or at
 * two that are one mistake, and one claim of the walk, named beside it, has to refuse it.
 *
 * <p>A proof that fails does not say why: a solver out of time fails it too. So a fault's check
 * asks for the opposite, a batch that takes some path of the changed method and breaks the claim
 * there, and expects "sat". The kernel as emitted is proved to have none, in its own file.
 *
 * <p>A fault is planted in every method that has the place, at once, and checked in each by
 * itself: a claim about a method reads no other method's body, only that a call returns some
 * answer.
 */
final class VarkaKernelFaults {

  private VarkaKernelFaults() {
  }

  /** Where in a method a fault goes: the instructions' indices, none in a method with no place. */
  private interface Place {
    List<Integer> in(List<Instruction> code);

    /** A place of one instruction, from its index, or -1 for no place. */
    static Place one(ToIntFunction<List<Instruction>> index) {
      return code -> {
        int at = index.applyAsInt(code);
        return at < 0 ? List.of() : List.of(at);
      };
    }
  }

  /** Writes what stands in the changed class where {@code at}, one of the place's, stood. */
  private interface Change {
    void write(CodeBuilder code, Instruction at, Shape shape);
  }

  /** A fault, how many of a kernel's methods have its place, and the end of the claim's name. */
  record Fault(String what, int methods, Place place, Change change, String claim) {

    /** The methods of {@code bytes} the fault goes into, each with the place's indices. */
    private Map<String, List<Integer>> places(byte[] bytes) {
      var places = new TreeMap<String, List<Integer>>();
      for (MethodModel m : ClassFile.of().parse(bytes).methods()) {
        List<Integer> at = place.in(instructions(m));
        if (!at.isEmpty()) {
          places.put(m.methodName().stringValue(), at);
        }
      }
      if (places.size() != methods) {
        throw new IllegalArgumentException(what + " has a place in " + places.keySet()
            + ", not in " + methods + " methods");
      }
      return places;
    }

    /** The class with the fault in every method that has the place. */
    byte[] plant(byte[] bytes, Shape shape) {
      Map<String, List<Integer>> places = places(bytes);
      return ClassFile.of().transformClass(ClassFile.of().parse(bytes), (builder, e) -> {
        if (e instanceof MethodModel m && places.containsKey(m.methodName().stringValue())) {
          List<Integer> indices = places.get(m.methodName().stringValue());
          builder.transformMethod(m, MethodTransform.transformingCode(
              CodeTransform.ofStateful(() -> new CodeTransform() {
                private int at;

                @Override
                public void accept(CodeBuilder code, CodeElement element) {
                  if (element instanceof Instruction i && indices.contains(at++)) {
                    change.write(code, i, shape);
                  } else {
                    code.with(element);
                  }
                }
              })));
        } else {
          builder.with(e);
        }
      });
    }
  }

  private static List<Instruction> instructions(MethodModel m) {
    var out = new ArrayList<Instruction>();
    m.code().orElseThrow().forEach(e -> {
      if (e instanceof Instruction i) {
        out.add(i);
      }
    });
    return out;
  }

  /** {@code a >= b} for {@code a > b}: equal values give the same answer, so it is no fault. */
  static final Fault CONTROL =
      new Fault("GE for GT in the condition", 4, operator("GT"), reads("GE"), "");

  /** The faults that the proof of {@code kernel} has to refuse. */
  static List<Fault> of(Kernel kernel) {
    if (kernel.name().startsWith("add_")) {
      return List.of(
          // The sum overflowed when ((a ^ sum) & (b ^ sum)) < 0.
          new Fault("OR for AND in the overflow test", 4, operator("AND"), reads("OR"),
              "only a row that may decline is asked for"),
          new Fault("a store one lane off", 4, Place.one(VarkaKernelFaults::storeOrder),
              (code, at, shape) -> code.loadConstant(shape.laneBits() / 8L).ladd().with(at),
              "is at the group's first row of out0"),
          new Fault("a mask of every lane in the epilogue", 2,
              Place.one(VarkaKernelFaults::maskEnd),
              (code, _, _) -> code.loadConstant(Integer.MAX_VALUE),
              "output 0 is not written past the batch"));
    }
    if (kernel.name().startsWith("if_")) {
      var faults = new ArrayList<Fault>();
      faults.add(new Fault("LT for GT in the condition", 4, operator("GT"), reads("LT"),
          "output 0 has the right value in lane 0"));
      faults.add(new Fault("or for and in the validity word", 2,
          Place.one(VarkaKernelFaults::wordAnd),
          (code, _, _) -> code.with(OperatorInstruction.of(Opcode.LOR)),
          "output 0 is valid when lane 0's row is"));
      int lanes = kernel.shape().lanes();
      if (lanes < 8) {
        faults.add(new Fault("a store of validity to the whole byte", 1,
            Place.one(code -> call(code, "orValidityBitsAt" + lanes)),
            (code, at, _) -> {
              var store = (InvokeInstruction) at;
              code.invokestatic(store.owner().asSymbol(), "orValidityBitsAt8",
                  store.typeSymbol());
            },
            "output 0 keeps the other groups' validity"));
      }
      return faults;
    }
    if (kernel.name().startsWith("date_add_")) {
      return List.of(new Fault("LE for LT at the range's low end", 4, operator("LT"),
          reads("LE"), "only a row that may decline is asked for"));
    }
    String value = "output 0 has the right value in lane 0";
    if (kernel.name().startsWith("to_local_one_")) {
      return List.of(new Fault("the offset left out", 4, Place.one(VarkaKernelFaults::addend),
          (code, _, _) -> code.loadConstant(0L), value));
    }
    if (kernel.name().startsWith("to_local_steps_2_")) {
      String first = value + " after 1 of 2 changes";
      return List.of(
          new Fault("GT for GE in the first step", 4, operator("GE", 0, 2), reads("GT"), first),
          new Fault("the first step's difference subtracted", 4,
              code -> exactly(2, code, k -> summed(code, k)).stream().limit(1).toList(),
              (code, at, _) -> code.loadConstant(-1L).lmul().with(at), first),
          lastStepReadsTheOneBefore(2, first));
    }
    if (kernel.name().startsWith("to_local_steps_8_")) {
      // GT for GE in a step is no fault to plant here: cvc5 finds no batch for it in time.
      return List.of(lastStepReadsTheOneBefore(8, value + " after 7 of 8 changes"));
    }
    throw new IllegalArgumentException("no fault is planted in " + kernel.name());
  }

  /**
   * Two steps that read one change: the last of {@code steps} reads the arguments of the step
   * before it, a change and its difference, which step k has at 2k - 1 and 2k.
   */
  private static Fault lastStepReadsTheOneBefore(int steps, String claim) {
    return new Fault("two steps that read one change", 4,
        code -> exactly(2, code,
            k -> argument(code, k, 2 * steps - 1) || argument(code, k, 2 * steps)),
        (code, at, _) -> code.loadConstant(index(at) - 2), claim);
  }

  /**
   * The file that holds {@code kernel}'s faults to their claims: for each fault and each method
   * it is in, whether some batch breaks the claim on some path, which the solvers must answer
   * with "sat".
   */
  static String proof(Kernel kernel) {
    var script = new Script();
    byte[] emitted = kernel.emit();
    for (Fault fault : of(kernel)) {
      List<Check> checks = VarkaKernelWalk.checks(fault.plant(emitted, kernel.shape()), kernel);
      for (String method : fault.places(emitted).keySet()) {
        List<VarkaTerm> broken = checks.stream()
            .filter(c -> c.verdict().equals("unsat") && c.what().startsWith(method + " path ")
                && c.what().endsWith(fault.claim()))
            .map(c -> VarkaTerm.all(c.asserted())).toList();
        if (broken.isEmpty()) {
          throw new IllegalArgumentException(method + " of " + kernel.name()
              + " makes no claim: " + fault.claim());
        }
        script.check(method + " with " + fault.what() + " breaks the claim: " + fault.claim(),
            "sat", List.of(VarkaTerm.any(broken)));
      }
    }
    return script.toString();
  }

  // -------------------------------------------------------------------------------------------
  // Places and changes.
  // -------------------------------------------------------------------------------------------

  /** Every index {@code wanted} holds for. */
  private static List<Integer> every(List<Instruction> code, IntPredicate wanted) {
    return IntStream.range(0, code.size()).filter(wanted).boxed().toList();
  }

  /**
   * The {@code count} indices {@code wanted} holds for, or none where it holds for none. Another
   * count is refused: a fault planted in some of its places alone would be another fault.
   */
  private static List<Integer> exactly(int count, List<Instruction> code, IntPredicate wanted) {
    List<Integer> found = every(code, wanted);
    if (!found.isEmpty() && found.size() != count) {
      throw new IllegalArgumentException("not " + count + " places for a fault: " + found);
    }
    return found;
  }

  /** The one index {@code wanted} holds for, or -1 where there is none. */
  private static int only(List<Instruction> code, IntPredicate wanted) {
    List<Integer> found = every(code, wanted);
    if (found.size() > 1) {
      throw new IllegalArgumentException("places for one fault: " + found);
    }
    return found.isEmpty() ? -1 : found.get(0);
  }

  /** The one call of {@code method}, or -1. */
  private static int call(List<Instruction> code, String method) {
    return only(code, k -> code.get(k) instanceof InvokeInstruction c
        && c.name().equalsString(method));
  }

  /** Where the {@code VectorOperators} constant {@code name} is read. */
  private static Place operator(String name) {
    return Place.one(code -> only(code, k -> isOperator(code.get(k), name)));
  }

  /** The {@code k}th of the {@code count} places where {@code name} is read, from 0. */
  private static Place operator(String name, int k, int count) {
    return code -> exactly(count, code, at -> isOperator(code.get(at), name)).stream()
        .skip(k).limit(1).toList();
  }

  private static boolean isOperator(Instruction at, String name) {
    return at instanceof FieldInstruction f
        && f.owner().asSymbol().displayName().equals("VectorOperators")
        && f.name().equalsString(name);
  }

  /** Reads the {@code VectorOperators} constant {@code name}, of the same type, in its place. */
  private static Change reads(String name) {
    return (code, at, _) -> {
      var field = (FieldInstruction) at;
      code.getstatic(field.owner().asSymbol(), name, field.typeSymbol());
    };
  }

  /** The batch's end as the epilogue's mask reads it, which is {@code indexInRange}'s last. */
  private static int maskEnd(List<Instruction> code) {
    int call = call(code, "indexInRange");
    return call < 0 ? -1 : call - 1;
  }

  /** The byte order a store of values reads, right after its offset. */
  private static int storeOrder(List<Instruction> code) {
    int at = call(code, "intoMemorySegment");
    while (at >= 0 && !(code.get(at) instanceof FieldInstruction)) {
      at--;
    }
    return at;
  }

  /** The second and of the validity word {@code taken & a | ~taken & b}. */
  private static int wordAnd(List<Instruction> code) {
    return only(code, k -> k + 1 < code.size() && code.get(k).opcode() == Opcode.LAND
        && code.get(k + 1).opcode() == Opcode.LOR);
  }

  /** The scalar of the one {@code add} of a vector and a long. */
  private static int addend(List<Instruction> code) {
    int call = call(code, "add");
    return call < 0 ? -1 : call - 1;
  }

  /**
   * Whether the instruction at {@code k} loads the sum of the offsets so far, which the prelude
   * adds to a difference it has just read.
   */
  private static boolean summed(List<Instruction> code, int k) {
    return k > 0 && k + 1 < code.size() && code.get(k - 1).opcode() == Opcode.LALOAD
        && code.get(k) instanceof LoadInstruction load && load.typeKind() == TypeKind.LONG
        && code.get(k + 1).opcode() == Opcode.LADD;
  }

  /** Whether the instruction at {@code k} is the index {@code wanted} of a long that is read. */
  private static boolean argument(List<Instruction> code, int k, int wanted) {
    return k + 1 < code.size() && code.get(k + 1).opcode() == Opcode.LALOAD
        && index(code.get(k)) == wanted;
  }

  /** The int an instruction pushes, or -1 for another instruction. */
  private static int index(Instruction at) {
    return at instanceof ConstantInstruction c && c.constantValue() instanceof Integer v ? v : -1;
  }
}
