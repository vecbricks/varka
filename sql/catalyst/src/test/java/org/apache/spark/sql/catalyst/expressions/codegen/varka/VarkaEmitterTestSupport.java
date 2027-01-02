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

import java.lang.classfile.Attribute;
import java.lang.classfile.ClassFile;
import java.lang.classfile.ClassModel;
import java.lang.classfile.CodeElement;
import java.lang.classfile.Instruction;
import java.lang.classfile.Label;
import java.lang.classfile.MethodModel;
import java.lang.classfile.Opcode;
import java.lang.classfile.constantpool.ClassEntry;
import java.lang.classfile.constantpool.Utf8Entry;
import java.lang.classfile.instruction.BranchInstruction;
import java.lang.classfile.instruction.ConstantInstruction;
import java.lang.classfile.instruction.ExceptionCatch;
import java.lang.classfile.instruction.FieldInstruction;
import java.lang.classfile.instruction.IncrementInstruction;
import java.lang.classfile.instruction.InvokeDynamicInstruction;
import java.lang.classfile.instruction.InvokeInstruction;
import java.lang.classfile.instruction.LabelTarget;
import java.lang.classfile.instruction.LoadInstruction;
import java.lang.classfile.instruction.LookupSwitchInstruction;
import java.lang.classfile.instruction.NewMultiArrayInstruction;
import java.lang.classfile.instruction.NewObjectInstruction;
import java.lang.classfile.instruction.NewPrimitiveArrayInstruction;
import java.lang.classfile.instruction.NewReferenceArrayInstruction;
import java.lang.classfile.instruction.StoreInstruction;
import java.lang.classfile.instruction.SwitchCase;
import java.lang.classfile.instruction.TableSwitchInstruction;
import java.lang.classfile.instruction.TypeCheckInstruction;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import java.util.stream.Collectors;

/**
 * Java shim over the Class-File API for the Scala test suites: everything they need to read
 * back an emitted class - verification, a method's size and invocation count, and a symbolic
 * rendering of every method body for the emitted-bytes oracle. Scala 2.13's typechecker hits an
 * "illegal cyclic reference" on the Class-File API's sealed hierarchy (the same bug that keeps
 * {@code VarkaLoopEmitter} itself in Java), so the suites go through this class rather than
 * touching the API directly.
 */
public final class VarkaEmitterTestSupport {

  /**
   * The scratch address a kernel's {@code run} takes for {@code rows} rows (VARKA-198): zero for
   * a kernel that asks for none, otherwise the thread's fallback buffer, the one the kernel's
   * own seven-argument form takes ({@link VarkaScratch}).
   */
  public static long scratch(VarkaFusedKernel kernel, int rows) {
    int perRow = kernel.scratchBytesPerRow();
    return perRow == 0 ? 0L : VarkaScratch.forRows(perRow, rows);
  }

  /**
   * The chain cap of {@code root}'s tree under {@code options}
   * ({@code VarkaEmitBudget.chainDepthCap}, whose class is package-private), for a caller outside
   * the package. It is called by reflection: a benchmark job loads the test classes by another
   * class loader than the engine's, and there this class is not in the engine's package.
   */
  public static int chainDepthCap(VarkaEmitOptions options, VarkaVectorIR root) {
    try {
      var cap = Class.forName(VarkaLoopEmitter.class.getPackageName() + ".VarkaEmitBudget")
          .getDeclaredMethod("chainDepthCap", VarkaEmitOptions.class, VarkaVectorIR.class);
      cap.setAccessible(true);
      return (int) cap.invoke(null, options, root);
    } catch (ReflectiveOperationException e) {
      throw new IllegalStateException(e);
    }
  }

  /**
   * The seconds after which a warm-up gives a kernel up ({@code VarkaKernelWarmup.deadlineSeconds},
   * package-private), called by reflection as {@link #chainDepthCap} is, and for its reason.
   */
  public static int warmupDeadlineSeconds() {
    try {
      var deadline = VarkaKernelWarmup.class.getDeclaredMethod("deadlineSeconds");
      deadline.setAccessible(true);
      return (int) deadline.invoke(null);
    } catch (ReflectiveOperationException e) {
      throw new IllegalStateException(e);
    }
  }

  private VarkaEmitterTestSupport() {
  }

  /** Runs class-file verification and returns the error messages; empty means verified. */
  public static List<String> verify(byte[] bytes) {
    return ClassFile.of().verify(bytes).stream()
        .map(Throwable::getMessage)
        .collect(Collectors.toList());
  }

  /**
   * Whether the class carries an attribute with the given name, parsed <i>without</i> any
   * custom mapper - the view a third-party class-file tool gets, where an unregistered custom
   * attribute is opaque but still present under its name (the VARKA-13 telemetry tests).
   */
  public static boolean hasAttributeNamed(byte[] bytes, String name) {
    return ClassFile.of().parse(bytes).attributes().stream()
        .anyMatch(attr -> attr.attributeName().equalsString(name));
  }

  /**
   * The named method's bytecode size - the length of its {@code Code} attribute, which is what
   * HotSpot measures against {@code HugeMethodLimit} (8000 bytes by default) when it decides
   * whether to compile the method at all. Past that limit the method is never compiled by C1 or
   * C2 and runs interpreted with boxed vectors, so this is the number a wide emitted body has to
   * stay under; see {@code m4/PLAN.md}'s VARKA-44. Fails when the method does not
   * exist: a zero would let a test that names a method the layout no longer emits compare zero
   * with zero and pass while asserting nothing, which is how a renamed method goes unnoticed.
   */
  public static int codeSize(byte[] bytes, String methodName) {
    return code(bytes, methodName).map(c -> c.codeLength()).orElse(0);
  }

  /**
   * A method's {@code max_locals}: the size of its frame, which is what the slot planner decides
   * and what the class-file stack maps are computed over (VARKA-191). Fails when the method does
   * not exist, for {@link #codeSize}'s reason.
   */
  public static int maxLocals(byte[] bytes, String methodName) {
    return code(bytes, methodName).map(c -> c.maxLocals()).orElse(0);
  }

  /**
   * The named method's {@code Code} attribute, empty for a method without code; the lookup
   * {@link #codeSize} and {@link #maxLocals} share, failing like them for a method not there.
   */
  private static java.util.Optional<java.lang.classfile.attribute.CodeAttribute> code(
      byte[] bytes, String methodName) {
    for (java.lang.classfile.MethodModel method : ClassFile.of().parse(bytes).methods()) {
      if (method.methodName().equalsString(methodName)) {
        return method.code().map(c -> (java.lang.classfile.attribute.CodeAttribute) c);
      }
    }
    throw missing(bytes, methodName);
  }

  /** The failure {@link #codeSize} and {@link #invocationCount} give for a method not there. */
  private static IllegalArgumentException missing(byte[] bytes, String methodName) {
    return new IllegalArgumentException("the class has no method " + methodName + "; it has "
        + methodNames(bytes));
  }

  /**
   * Every method with code, from one parse of the class: its code length, its
   * {@code max_locals}, and how many instructions invoke a method on each of {@code owners}, in
   * that order. What {@link #codeSize}, {@link #maxLocals} and {@link #invocationCount} give one
   * method per parse, for a test that reads every method of a large class.
   */
  public static java.util.Map<String, int[]> methodProfile(byte[] bytes, List<String> owners) {
    java.util.Map<String, int[]> profile = new java.util.LinkedHashMap<>();
    for (java.lang.classfile.MethodModel method : ClassFile.of().parse(bytes).methods()) {
      if (method.code().isEmpty()) {
        continue;
      }
      java.lang.classfile.attribute.CodeAttribute code =
          (java.lang.classfile.attribute.CodeAttribute) method.code().get();
      int[] row = new int[2 + owners.size()];
      row[0] = code.codeLength();
      row[1] = code.maxLocals();
      for (java.lang.classfile.CodeElement element : code) {
        if (element instanceof java.lang.classfile.instruction.InvokeInstruction invoke) {
          int k = owners.indexOf(invoke.owner().asInternalName().replace('/', '.'));
          if (k >= 0) {
            row[2 + k]++;
          }
        }
      }
      profile.put(method.methodName().stringValue(), row);
    }
    return profile;
  }

  /**
   * How many instructions in the named method invoke a method on {@code owner} (a binary class
   * name, e.g. {@code jdk.incubator.vector.IntVector}) - the emitted lane-op count, read off
   * the class file rather than counted in the emitter's source. It is the deterministic half
   * of an optimization's deliverable: a test can pin exactly how many lane ops a lowering
   * costs, where a timing can only say that it did not get slower. Fails when the method does
   * not exist, for {@link #codeSize}'s reason.
   */
  public static int invocationCount(byte[] bytes, String methodName, String owner) {
    return invocationCount(bytes, methodName, owner, List.of());
  }

  /**
   * {@link #invocationCount} with the named callees left out. The owner-wide count answers "how
   * many lane ops", which is the right question for {@code jdk.incubator.vector.IntVector} and
   * the wrong one for {@code VarkaVectorSupport}: {@code loadSegment} emits an
   * {@code ofAddress} for every segment the body touches, in every body mode, so a count that
   * includes it can never reach zero however much validity work is removed, and VARKA-70's
   * registered targets of "0" would be unreachable with the tool that is supposed to read them.
   * Excluding {@code ofAddress} leaves exactly the validity work - the {@code validityBitsAt*}
   * reads, the {@code orValidityBitsAt*} and {@code orPartialValidityBitsAt*} writes, and
   * VARKA-70's whole-batch {@code copyValidity}/{@code andValidity}/{@code orValidity}.
   *
   * <p>The match is exact, never a prefix, for {@link #invokedNames}' reason: the helpers carry
   * a lane-count suffix (VARKA-46), and {@code orValidityBitsAt} is a prefix of
   * {@code orValidityBitsAt16}. An excluded name that the method does not invoke is not an
   * error - the exclusion list says what the metric is, not what the body contains.
   */
  public static int invocationCount(
      byte[] bytes, String methodName, String owner, List<String> excludedCallees) {
    int count = 0;
    for (java.lang.classfile.MethodModel method : ClassFile.of().parse(bytes).methods()) {
      if (!method.methodName().equalsString(methodName) || method.code().isEmpty()) {
        continue;
      }
      for (java.lang.classfile.CodeElement element : method.code().get()) {
        if (element instanceof java.lang.classfile.instruction.InvokeInstruction invoke
            && invoke.owner().asInternalName().equals(owner.replace('.', '/'))
            && !excludedCallees.contains(invoke.name().stringValue())) {
          count++;
        }
      }
    }
    return count;
  }

  /** Every method the class declares, in declaration order - for tools that report per method
   *  and cannot name the Class-File API's types from Scala. */
  public static List<String> methodNames(byte[] bytes) {
    List<String> names = new java.util.ArrayList<>();
    for (java.lang.classfile.MethodModel method : ClassFile.of().parse(bytes).methods()) {
      names.add(method.methodName().stringValue());
    }
    return names;
  }

  /**
   * The distinct methods the whole class invokes on {@code owner}, sorted - the callee names
   * behind {@link #invocationCount}'s count. VARKA-46 picks a validity helper by the emitted
   * lane count, so which name a body carries is the assertion, and a substring test would not
   * do it: {@code orValidityBitsAt} is a prefix of {@code orValidityBitsAt16}.
   */
  public static List<String> invokedNames(byte[] bytes, String owner) {
    java.util.TreeSet<String> names = new java.util.TreeSet<>();
    for (java.lang.classfile.MethodModel method : ClassFile.of().parse(bytes).methods()) {
      if (method.code().isEmpty()) {
        continue;
      }
      for (java.lang.classfile.CodeElement element : method.code().get()) {
        if (element instanceof java.lang.classfile.instruction.InvokeInstruction invoke
            && invoke.owner().asInternalName().equals(owner.replace('.', '/'))) {
          names.add(invoke.name().stringValue());
        }
      }
    }
    return new java.util.ArrayList<>(names);
  }

  /**
   * The distinct static fields the whole class reads from {@code owner}, sorted. The emitted
   * species constant is one of these, and it is the concrete {@code SPECIES_512} rather than
   * {@code SPECIES_PREFERRED} wherever a width is baked (VARKA-46).
   */
  public static List<String> staticFieldsRead(byte[] bytes, String owner) {
    java.util.TreeSet<String> names = new java.util.TreeSet<>();
    for (java.lang.classfile.MethodModel method : ClassFile.of().parse(bytes).methods()) {
      if (method.code().isEmpty()) {
        continue;
      }
      for (java.lang.classfile.CodeElement element : method.code().get()) {
        if (element instanceof java.lang.classfile.instruction.FieldInstruction field
            && field.opcode() == java.lang.classfile.Opcode.GETSTATIC
            && field.owner().asInternalName().equals(owner.replace('.', '/'))) {
          names.add(field.name().stringValue());
        }
      }
    }
    return new java.util.ArrayList<>(names);
  }

  /**
   * The line numbers the named method's {@code LineNumberTable} attributes its instructions to,
   * in ascending order and without duplicates - the VARKA-16 mapping, read the way a debugger or
   * a stack trace reads it. Empty when the method carries no table (or does not exist).
   */
  public static List<Integer> lineNumbers(byte[] bytes, String methodName) {
    java.util.TreeSet<Integer> lines = new java.util.TreeSet<>();
    for (java.lang.classfile.MethodModel method : ClassFile.of().parse(bytes).methods()) {
      if (!method.methodName().equalsString(methodName)) {
        continue;
      }
      method.code()
          .flatMap(code -> code.findAttribute(java.lang.classfile.Attributes.lineNumberTable()))
          .ifPresent(table -> table.lineNumbers().forEach(info -> lines.add(info.lineNumber())));
    }
    return new java.util.ArrayList<>(lines);
  }

  /**
   * Everything about an emitted class that is not a method body: its flags, what it extends and
   * implements, the names of its attributes, and each method's flags beside its name. The method
   * bodies are hashed one by one; without this, a refactor could drop the
   * {@code VarkaFusedKernel} interface or the telemetry attribute, or widen a loop method to
   * public, and every body would still render identically.
   */
  public static String classSummary(byte[] bytes) {
    ClassModel model = ClassFile.of().parse(bytes);
    StringBuilder sb = new StringBuilder();
    sb.append("flags ").append(model.flags().flagsMask()).append('\n');
    sb.append("super ").append(model.superclass().map(ClassEntry::asInternalName).orElse("-"))
        .append('\n');
    model.interfaces().forEach(i -> sb.append("implements ").append(i.asInternalName())
        .append('\n'));
    model.attributes().stream().map(Attribute::attributeName).map(Utf8Entry::stringValue)
        .sorted().forEach(n -> sb.append("attribute ").append(n).append('\n'));
    for (MethodModel m : model.methods()) {
      sb.append("method ").append(m.flags().flagsMask()).append(' ')
          .append(m.methodName().stringValue()).append(m.methodType().stringValue()).append('\n');
    }
    return sb.toString();
  }

  /**
   * LDC, LDC_W and LDC2_W render alike: which of the three the Class-File API picks depends on
   * where the constant lands in the pool, so rendering the opcode would move a method's hash
   * when an unrelated constant was added ahead of it. bipush, sipush and the iconst family are
   * left as they are, since those are chosen by the value rather than by the pool.
   */
  private static String ldcNormalized(Opcode opcode) {
    return switch (opcode) {
      case LDC, LDC_W, LDC2_W -> "LDC";
      default -> opcode.toString();
    };
  }

  /**
   * Every method's body as a canonical text, keyed by name and descriptor, for the emitted-bytes
   * oracle (VARKA-85). One line per instruction: the opcode and its operands rendered
   * symbolically - a callee by owner, name and descriptor, a constant by its value, a branch by
   * a label numbered in order of first appearance - never by constant-pool index. So two
   * classes whose constant pools are laid out differently but whose methods do the same thing
   * render the same, and a difference in the rendering is a difference in what the method does.
   * Line-number and local-variable tables are left out: they are the emitter's IR map, not
   * behaviour. Exception ranges are kept, with their labels.
   */
  public static LinkedHashMap<String, String> methodBodies(byte[] bytes) {
    LinkedHashMap<String, String> out = new LinkedHashMap<>();
    for (MethodModel method : ClassFile.of().parse(bytes).methods()) {
      if (method.code().isEmpty()) {
        continue;
      }
      Map<Label, Integer> labels = new IdentityHashMap<>();
      java.util.function.Function<Label, String> name =
          l -> "L" + labels.computeIfAbsent(l, k -> labels.size());
      StringBuilder sb = new StringBuilder();
      for (CodeElement element : method.code().get()) {
        switch (element) {
          case LabelTarget t -> sb.append(name.apply(t.label())).append(":\n");
          case ExceptionCatch c -> sb.append("try ").append(name.apply(c.tryStart())).append(' ')
              .append(name.apply(c.tryEnd())).append(" handler ").append(name.apply(c.handler()))
              .append(' ').append(c.catchType().map(t -> t.asInternalName()).orElse("any"))
              .append('\n');
          case InvokeInstruction i -> sb.append(i.opcode()).append(' ')
              .append(i.owner().asInternalName()).append('.').append(i.name().stringValue())
              .append(i.type().stringValue()).append('\n');
          case InvokeDynamicInstruction i -> sb.append(i.opcode()).append(' ')
              .append(i.name().stringValue()).append(i.type().stringValue()).append(' ')
              .append(i.bootstrapMethod()).append(i.bootstrapArgs()).append('\n');
          case FieldInstruction f -> sb.append(f.opcode()).append(' ')
              .append(f.owner().asInternalName()).append('.').append(f.name().stringValue())
              .append(':').append(f.type().stringValue()).append('\n');
          case ConstantInstruction c -> sb.append(ldcNormalized(c.opcode())).append(' ')
              .append(c.constantValue()).append('\n');
          case LoadInstruction l -> sb.append(l.opcode()).append(' ').append(l.slot()).append('\n');
          case StoreInstruction s -> sb.append(s.opcode()).append(' ').append(s.slot())
              .append('\n');
          case IncrementInstruction i -> sb.append(i.opcode()).append(' ').append(i.slot())
              .append(' ').append(i.constant()).append('\n');
          case BranchInstruction b -> sb.append(b.opcode()).append(' ')
              .append(name.apply(b.target())).append('\n');
          case TableSwitchInstruction t -> {
            sb.append(t.opcode()).append(' ').append(t.lowValue()).append(' ')
                .append(t.highValue()).append(" default ").append(name.apply(t.defaultTarget()));
            for (SwitchCase c : t.cases()) {
              sb.append(' ').append(c.caseValue()).append("->").append(name.apply(c.target()));
            }
            sb.append('\n');
          }
          case LookupSwitchInstruction t -> {
            sb.append(t.opcode()).append(" default ").append(name.apply(t.defaultTarget()));
            for (SwitchCase c : t.cases()) {
              sb.append(' ').append(c.caseValue()).append("->").append(name.apply(c.target()));
            }
            sb.append('\n');
          }
          case TypeCheckInstruction t -> sb.append(t.opcode()).append(' ')
              .append(t.type().asInternalName()).append('\n');
          case NewObjectInstruction n -> sb.append(n.opcode()).append(' ')
              .append(n.className().asInternalName()).append('\n');
          case NewPrimitiveArrayInstruction n -> sb.append(n.opcode()).append(' ')
              .append(n.typeKind()).append('\n');
          case NewReferenceArrayInstruction n -> sb.append(n.opcode()).append(' ')
              .append(n.componentType().asInternalName()).append('\n');
          case NewMultiArrayInstruction n -> sb.append(n.opcode()).append(' ')
              .append(n.arrayType().asInternalName()).append(' ').append(n.dimensions())
              .append('\n');
          // Operators, stack ops, conversions, array loads and stores, returns, throws, monitors,
          // nops: the opcode says everything.
          case Instruction i -> sb.append(i.opcode()).append('\n');
          // Line numbers, local variable tables, character ranges: not behaviour.
          default -> { }
        }
      }
      out.put(
          method.methodName().stringValue() + method.methodType().stringValue(), sb.toString());
    }
    return out;
  }

  /**
   * The exception the Class-File API throws for a class with one static method of
   * {@code codeLength} bytes of code, or null when it builds the class: how the suites pin the
   * refusal {@code VarkaEmittedClass.refused} reads, in the JDK's own words rather than a copy of
   * them, so that a JDK that changes the words fails a test and not a night's fuzzing.
   */
  public static IllegalArgumentException refusalOfMethod(int codeLength) {
    try {
      ClassFile.of().build(java.lang.constant.ClassDesc.of("VarkaCapProbe"), b ->
          b.withMethodBody("m", java.lang.constant.MethodTypeDesc.of(
              java.lang.constant.ConstantDescs.CD_void),
              java.lang.reflect.AccessFlag.STATIC.mask(), cb -> {
                for (int i = 1; i < codeLength; i++) {
                  cb.nop();
                }
                cb.return_();
              }));
      return null;
    } catch (IllegalArgumentException e) {
      return e;
    }
  }

  /**
   * The exception the Class-File API throws for a class whose constant pool needs
   * {@code entries} distinct names, or null when it builds the class; the pool's counterpart of
   * {@link #refusalOfMethod}.
   */
  public static IllegalArgumentException refusalOfConstantPool(int entries) {
    try {
      ClassFile.of().build(java.lang.constant.ClassDesc.of("VarkaPoolProbe"), b -> {
        for (int i = 0; i < entries; i++) {
          b.withField("f" + i, java.lang.constant.ConstantDescs.CD_int,
              java.lang.reflect.AccessFlag.STATIC.mask());
        }
      });
      return null;
    } catch (IllegalArgumentException e) {
      return e;
    }
  }

  /**
   * Waits for at most {@code maxMillis} until C2 has nothing queued and nothing compiling, and
   * returns whether it has. A load that cannot be read counts as not idle, so a JVM that does not
   * serve the diagnostic command shows as a wait that ran out and not as a quiet compiler. It
   * reads the {@code Compiler.queue} diagnostic command every 10 ms, each reading a safepoint, so
   * it is for the gaps between timed runs. An interrupt does not end the wait, which would let
   * the caller's next wait spin without sleeping; the flag is set again when the wait ends.
   */
  public static boolean awaitC2Idle(long maxMillis) {
    long deadline = System.nanoTime() + maxMillis * 1_000_000L;
    boolean interrupted = false;
    try {
      while (true) {
        if (VarkaKernelWarmup.c2Load() == 0) {
          return true;
        }
        if (System.nanoTime() >= deadline) {
          return false;
        }
        try {
          Thread.sleep(10);
        } catch (InterruptedException e) {
          interrupted = true;
        }
      }
    } finally {
      if (interrupted) {
        Thread.currentThread().interrupt();
      }
    }
  }

  /**
   * The level of each dense loop method {@code kernelClass} declares, as the code list shows it
   * now: the highest level among the method's versions in use, 4 for C2's code, 1 to 3 for C1's,
   * 0 where none is installed. A version made by on-stack replacement is not told from a
   * standard one here (the list does not mark it; {@link VarkaTierWitness} does, from a JFR
   * stream), so a loop that C2 compiled only for a loop already running reads as 4, and a loop C2
   * inlined into its caller as lower than that. The code list is the JVM's own and current.
   *
   * <p>A JVM that does not serve the code list gives an empty map, which {@link #allLoopsC2}
   * reads as not C2: the caller then times its arm as it is rather than failing the run. Use
   * {@link Settle} as a settling condition, which sees what this cannot.
   */
  public static java.util.Map<String, Integer> loopLevels(Class<?> kernelClass) {
    return loopLevels(kernelClass, true);
  }

  /**
   * {@link #loopLevels(Class)} for the loop methods of one side: the dense ones, or the masked
   * ones, which are the only loops of a kernel whose output can be null where its inputs are not
   * (a TRY arithmetic's), since such a kernel has no dense side.
   */
  public static java.util.Map<String, Integer> loopLevels(Class<?> kernelClass, boolean dense) {
    return loopLevels(kernelClass, dense, VarkaTierWitness::readCodeList);
  }

  /**
   * {@link #loopLevels(Class, boolean)} on a given reading of the code list. The reader is a
   * parameter so that a test can show the unavailable-command policy without a JVM that lacks
   * the command: a reader that throws {@link IllegalStateException} leaves every declared loop
   * of the side at level 0. The names survive, so a settle built from the key set still knows
   * which loops it is about, and no loop reads as C2 code.
   */
  public static java.util.Map<String, Integer> loopLevels(
      Class<?> kernelClass, boolean dense, Supplier<String> codeList) {
    var levels = new TreeMap<String, Integer>();
    for (java.lang.reflect.Method m : kernelClass.getDeclaredMethods()) {
      if (VarkaMethodNames.isLoop(m.getName(), dense)) {
        levels.put(m.getName(), 0);
      }
    }
    String listing;
    try {
      listing = codeList.get();
    } catch (IllegalStateException e) {
      // The JVM does not serve the code list. Every declared loop stays at level 0: the names
      // survive for the settle, nothing reads as C2 code, and the caller times the arm as it
      // is, with the reason its settle state carries.
      return Collections.unmodifiableMap(levels);
    }
    for (VarkaTierWitness.CodeEntry e : VarkaTierWitness.parse(listing, kernelClass.getName())) {
      if (e.inUse() && levels.containsKey(e.method())) {
        levels.merge(e.method(), e.level(), Math::max);
      }
    }
    return levels;
  }

  /** Whether every loop of {@code levels}, as {@link #loopLevels} reads them, is C2 code. */
  public static boolean allLoopsC2(java.util.Map<String, Integer> levels) {
    return !levels.isEmpty() && levels.values().stream().allMatch(l -> l == 4);
  }

  // ---------------------------------------------------------------------------------------------
  // Settling an arm on the tier witness.
  // ---------------------------------------------------------------------------------------------

  /** The most C2 is waited for after one drive, in ms. */
  private static final long IDLE_WAIT_MILLIS = 10_000;

  /** The longest one wait for the tier witness's recording to deliver may take, in ms. */
  private static final long SETTLE_WAIT_MILLIS = 10_000;

  /**
   * One arm's warm-up, settled on the tier witness (VARKA-442): {@link #drive} drives the arm
   * until every named loop method, and every extra method named, is C2 code as the witness
   * confirms it, and the last two drives took the same time; an arm with {@code c2Required}
   * false settles on drive times alone.
   *
   * <p>The caller starts the witness ({@link VarkaTierWitness#get}) before the arm's first call
   * and watches every class it drives: a compile that finishes before its class is watched is
   * unknown to the recording, so a strict verdict never counts it. {@link #drive} only reads
   * the witness the caller started.
   *
   * <p>The loop is the decimal store benchmark's: at least {@code minDrives} drives, C2 idle
   * after each ({@link #awaitC2Idle}), and the last two within {@code steadyFraction} of each
   * other; only then is the recording settled and the code list read through {@link
   * VarkaTierWitness#confirmed}. A diagnostic command the JVM does not serve does not end the
   * run: an unreadable code list or queue leaves the arm not settled, timed as it is, with that
   * as the reason in its {@link TierState}. A recording that does not deliver in time is the
   * recoverable "recording behind"; any other witness failure propagates.
   */
  public record Settle(
      Class<?> kernelClass,
      Set<String> loops,
      Map<Class<?>, Set<String>> alsoC2,
      Runnable drive,
      Bounds bounds,
      boolean c2Required) {

    public Settle {
      Objects.requireNonNull(kernelClass, "kernelClass");
      Objects.requireNonNull(drive, "drive");
      Objects.requireNonNull(bounds, "bounds");
      loops = Set.copyOf(loops);
      alsoC2 = Map.copyOf(alsoC2);
    }

    /** The bounds one settle runs under: the least drives, the steady fraction, the warm wait. */
    public record Bounds(int minDrives, double steadyFraction, long warmWaitMillis) {
      public Bounds {
        if (minDrives < 2) {
          throw new IllegalArgumentException("a settle compares two drives: minDrives is "
              + minDrives);
        }
        if (!(steadyFraction > 0)) {
          throw new IllegalArgumentException("the steady fraction must be positive: "
              + steadyFraction);
        }
        if (warmWaitMillis <= 0) {
          throw new IllegalArgumentException("the warm wait must be positive: " + warmWaitMillis);
        }
      }
    }

    /**
     * Drives {@code settle}'s arm and returns how its warm-up ended. The caller must have started
     * the witness ({@link VarkaTierWitness#get}) before the arm's first call and watched the
     * kernel class and every class named in {@code settle.alsoC2}: a compile that finishes
     * before its class is watched is unknown to the recording, so no verdict would ever confirm
     * it. A class that was not watched fails here rather than settling an arm that never can.
     */
    public static TierState drive(Settle settle) {
      long deadline = System.nanoTime()
          + TimeUnit.MILLISECONDS.toNanos(settle.bounds().warmWaitMillis());
      var witness = VarkaTierWitness.get();
      if (!witness.isWatching(settle.kernelClass())) {
        throw new IllegalStateException("the settle's kernel class " + settle.kernelClass()
            + " is not watched: its compiles cannot be confirmed");
      }
      for (Class<?> extra : settle.alsoC2().keySet()) {
        if (!witness.isWatching(extra)) {
          throw new IllegalStateException("the settle's extra class " + extra
              + " is not watched: its compiles cannot be confirmed");
        }
      }
      long previous = 0;
      int drives = 0;
      while (true) {
        long start = System.nanoTime();
        settle.drive().run();
        long took = System.nanoTime() - start;
        drives++;
        boolean idle = awaitC2Idle(IDLE_WAIT_MILLIS);
        boolean steady = previous > 0
            && Math.abs(took - previous) <= previous * settle.bounds().steadyFraction();
        boolean waited = false;
        boolean delivered = false;
        Tiers tiers = null;
        if (drives >= settle.bounds().minDrives() && idle && steady) {
          if (!settle.c2Required()) {
            // The arm's level is not what it is timed on: drive times alone settle it.
            return settled(drives, took, previous, idle, readTiers(settle, witness));
          }
          waited = true;
          delivered = recorded(witness);
          if (delivered) {
            tiers = readTiers(settle, witness);
            if (tiers != null && tiers.c2()) {
              return settled(drives, took, previous, idle, tiers);
            }
            if (tiers == null) {
              // The code list is unreadable, so no loop's level can be confirmed: the arm is
              // timed as it is now, with the reason, rather than driven to the bound.
              return new TierState(false, drives, took, previous, idle, Map.of(), Map.of(),
                  Map.of(), "the code list unreadable",
                  why(settle, took, previous, idle, "the code list unreadable"));
            }
          }
        }
        if (System.nanoTime() > deadline) {
          if (!waited && settle.c2Required()) {
            delivered = recorded(witness);
          }
          if (tiers == null) {
            tiers = readTiers(settle, witness);
          }
          String reason = tiers == null ? "the code list unreadable"
              : !idle && VarkaKernelWarmup.c2Load() < 0 ? "the queue unreadable"
              : settle.c2Required() && !delivered ? "the tier witness's recording behind"
              : "";
          return new TierState(false, drives, took, previous, idle,
              VarkaEmitterTestSupport.loops(tiers), VarkaEmitterTestSupport.also(tiers),
              VarkaEmitterTestSupport.levels(tiers), reason,
              why(settle, took, previous, idle, reason));
        }
        previous = took;
      }
    }
  }

  /** One read of the tier state: each method's verdict and every kernel method's level. */
  private record Tiers(Map<String, Boolean> loopsC2, Map<String, Boolean> alsoC2,
      Map<String, Integer> kernelLevels) {

    /**
     * Whether every loop and extra method is C2 code, and at least one loop was asked about: a
     * kernel with no dense loop reads as unsettled.
     */
    boolean c2() {
      return !loopsC2.isEmpty() && !loopsC2.containsValue(false)
          && !alsoC2.containsValue(false);
    }
  }

  /**
   * How an arm's warm-up ended: whether it settled, after how many drives, the last two drives'
   * times and whether C2 was idle after the last, the witness's verdicts per loop and per extra
   * method, every compiled method of the kernel class at its highest level (for the note), the
   * one-clause reason it did not settle, and {@link #why}, the parenthetical a note prints.
   */
  public record TierState(
      boolean settled,
      int drives,
      long lastDriveNanos,
      long previousDriveNanos,
      boolean c2Idle,
      Map<String, Boolean> loopsC2,
      Map<String, Boolean> alsoC2,
      Map<String, Integer> kernelLevels,
      String reason,
      String why) {

    public TierState {
      loopsC2 = Collections.unmodifiableMap(new TreeMap<>(loopsC2));
      alsoC2 = Collections.unmodifiableMap(new TreeMap<>(alsoC2));
      kernelLevels = Collections.unmodifiableMap(new TreeMap<>(kernelLevels));
    }
  }

  /** The settled state, with the tier read kept for the note. */
  private static TierState settled(int drives, long took, long previous, boolean idle,
      Tiers tiers) {
    return new TierState(true, drives, took, previous, idle, loops(tiers), also(tiers),
        levels(tiers), "", "");
  }

  private static Map<String, Boolean> loops(Tiers tiers) {
    return tiers == null ? Map.of() : tiers.loopsC2();
  }

  private static Map<String, Boolean> also(Tiers tiers) {
    return tiers == null ? Map.of() : tiers.alsoC2();
  }

  private static Map<String, Integer> levels(Tiers tiers) {
    return tiers == null ? Map.of() : tiers.kernelLevels();
  }

  /**
   * The tiers now, from one read of the code list, or null where the JVM does not serve the
   * code list. Each loop and extra method gets its own {@link VarkaTierWitness.Decision}, read
   * after {@link VarkaTierWitness#settle} so that a version compiled before it is known, which
   * is what tells an on-stack replacement from a method's own version and sees a method C2
   * inlined into a caller.
   */
  private static Tiers readTiers(Settle settle, VarkaTierWitness witness) {
    String codeList;
    try {
      codeList = VarkaTierWitness.readCodeList();
    } catch (IllegalStateException e) {
      return null;
    }
    List<VarkaTierWitness.CodeEntry> kernelCode =
        VarkaTierWitness.parse(codeList, settle.kernelClass().getName());
    var loopsC2 = new TreeMap<String, Boolean>();
    for (String loop : settle.loops()) {
      loopsC2.put(loop, witness.confirmed(
          new VarkaTierWitness.Decision(kernelCode, Set.of(loop), true)));
    }
    var alsoC2 = new TreeMap<String, Boolean>();
    for (Map.Entry<Class<?>, Set<String>> extra : settle.alsoC2().entrySet()) {
      List<VarkaTierWitness.CodeEntry> code =
          VarkaTierWitness.parse(codeList, extra.getKey().getName());
      for (String method : extra.getValue()) {
        alsoC2.put(method, witness.confirmed(
            new VarkaTierWitness.Decision(code, Set.of(method), true)));
      }
    }
    var kernelLevels = new TreeMap<String, Integer>();
    for (VarkaTierWitness.CodeEntry e : kernelCode) {
      if (e.inUse()) {
        kernelLevels.merge(e.method(), e.level(), Math::max);
      }
    }
    return new Tiers(loopsC2, alsoC2, kernelLevels);
  }

  /**
   * Waits up to {@link #SETTLE_WAIT_MILLIS} for the recording to deliver what the drives
   * compiled. False where it did not deliver in time, which a loaded runner can reach and which
   * the outcome records as "the tier witness's recording behind"; any other failure of the
   * witness propagates, an interrupt among them.
   */
  private static boolean recorded(VarkaTierWitness witness) {
    try {
      witness.settle(SETTLE_WAIT_MILLIS);
      return true;
    } catch (IllegalStateException e) {
      // VarkaTierWitness.waitUntil's message for a timeout, its one recoverable failure.
      if (e.getMessage() != null && e.getMessage().contains("did not deliver")) {
        return false;
      }
      throw e;
    }
  }

  /**
   * The failure clause a note prints for an arm that did not settle: the bound it ran out, the
   * last two drives, whether C2 was idle, and {@code reason} when there is one.
   */
  private static String why(Settle settle, long took, long previous, boolean idle,
      String reason) {
    return " after " + settle.bounds().warmWaitMillis() + " ms (the last drive "
        + TimeUnit.NANOSECONDS.toMicros(took) + " us after "
        + TimeUnit.NANOSECONDS.toMicros(previous) + " us, C2 " + (idle ? "idle" : "busy")
        + (reason.isEmpty() ? "" : ", " + reason) + "; timed as it is)";
  }
}
