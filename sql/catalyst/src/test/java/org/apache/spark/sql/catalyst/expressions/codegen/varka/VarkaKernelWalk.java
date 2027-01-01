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

import static org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaTerm.FALSE;
import static org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaTerm.TRUE;
import static org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaTerm.add;
import static org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaTerm.all;
import static org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaTerm.and;
import static org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaTerm.any;
import static org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaTerm.eq;
import static org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaTerm.ite;
import static org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaTerm.le;
import static org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaTerm.lshr;
import static org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaTerm.lt;
import static org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaTerm.mul;
import static org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaTerm.not;
import static org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaTerm.of;
import static org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaTerm.signExtend;

import java.lang.classfile.ClassFile;
import java.lang.classfile.Instruction;
import java.lang.classfile.Label;
import java.lang.classfile.MethodModel;
import java.lang.classfile.instruction.ArrayLoadInstruction;
import java.lang.classfile.instruction.BranchInstruction;
import java.lang.classfile.instruction.ConstantInstruction;
import java.lang.classfile.instruction.ConvertInstruction;
import java.lang.classfile.instruction.ExceptionCatch;
import java.lang.classfile.instruction.FieldInstruction;
import java.lang.classfile.instruction.InvokeInstruction;
import java.lang.classfile.instruction.LabelTarget;
import java.lang.classfile.instruction.LoadInstruction;
import java.lang.classfile.instruction.OperatorInstruction;
import java.lang.classfile.instruction.ReturnInstruction;
import java.lang.classfile.instruction.StackInstruction;
import java.lang.classfile.instruction.StoreInstruction;
import java.lang.constant.ClassDesc;
import java.lang.constant.ConstantDesc;
import java.lang.constant.ConstantDescs;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.stream.IntStream;

import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaKernelBatch.Array;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaKernelBatch.Buffer;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaKernelProofs.Kernel;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaTerm.Var;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaTermReference.Answer;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorRules.Rule;
import org.apache.spark.sql.catalyst.expressions.codegen.varka.VarkaVectorRules.Shape;

/**
 * Follows an emitted kernel's bytecode with unknowns in place of its inputs, and collects what
 * must hold for the kernel to compute its trees on every batch (VARKA-684 part 4). The claims are
 * proved by the solvers and not here; this class knows the JVM's instructions, and takes what a
 * call does from {@link VarkaVectorRules} and what a tree means from {@link VarkaTermReference}.
 *
 * <p><b>What it takes as given</b> is {@link VarkaKernelBatch}, the kernel's contract: each buffer
 * holds the batch's rows, an output overlaps no other buffer, a column's null count agrees with
 * its bitmap, and the changes in a zone node's arguments rise. Every other fact a claim rests on is
 * a branch the path took, or a claim of its own.
 *
 * <p><b>How it covers every row.</b> The loop is cut at its head and followed once, at any row
 * {@code i} that is a multiple of the lanes. The rows before {@code i} are done and the rows from
 * {@code i} on are as {@code prepareOutputValidity} left them: true at row 0, and kept by a
 * group that writes its own rows alone, which is a claim, since at 2 and 4 lanes a byte of
 * validity holds several groups. The epilogue is the same step at the first row the loop leaves.
 *
 * <p>A path is not merged with another. So that no proof holds only because its facts contradict
 * each other, each path is also a check that some batch takes it, up to its first use of a buffer.
 * An instruction, a field or a call the walk does not know stops it with its name.
 */
final class VarkaKernelWalk {

  /** What a local or a stack slot holds. */
  private sealed interface Value permits Entry, Bits, Lanes, Segment, Token { }

  /** An array the kernel is given. */
  private record Entry(Array array) implements Value { }

  private record Bits(VarkaTerm term) implements Value { }

  /** A vector, or a mask. */
  private record Lanes(List<VarkaTerm> terms) implements Value { }

  private record Segment(Buffer buffer, VarkaTerm size) implements Value { }

  private enum Kind { THIS, NULL, SPECIES, OPERATOR, ORDER, TEXT }

  private record Token(Kind kind, String text) implements Value { }

  /**
   * One check of the proof file. A claim is the question whether a batch can take its path and
   * break it, and expects "unsat"; that a batch can take the path at all expects "sat".
   */
  record Check(String what, String verdict, List<VarkaTerm> asserted) { }

  /** A method's instructions, and where each branch goes. */
  private record Code(String name, List<Instruction> at, Map<Label, Integer> labels) {
    int target(BranchInstruction b) {
      return labels.get(b.target());
    }

    /** The jump back to the loop's head, or -1 for a method with no loop. */
    int back() {
      int back = -1;
      for (int k = 0; k < at.size(); k++) {
        if (at.get(k) instanceof BranchInstruction b && target(b) <= k) {
          if (back >= 0) {
            throw new IllegalArgumentException("two jumps back in " + name);
          }
          back = k;
        }
      }
      return back;
    }

    int head() {
      return target((BranchInstruction) at.get(back()));
    }

    /** Where the loop's first branch out of it goes. */
    int exit() {
      return IntStream.range(head(), back()).filter(k -> at.get(k) instanceof BranchInstruction b
          && target(b) > back()).map(k -> target((BranchInstruction) at.get(k))).findFirst()
          .orElseThrow(() -> new IllegalArgumentException("no way out of the loop of " + name));
    }
  }

  /** One path's state, copied where the path forks. */
  private static final class State {
    int pc;
    List<Value> stack = new ArrayList<>();
    Map<Integer, Value> locals = new TreeMap<>();
    List<VarkaTerm> facts = new ArrayList<>();
    Map<Buffer, List<VarkaTerm>> memory = new HashMap<>();
    /** The first row of the group the path is at, or null outside one. */
    VarkaTerm row;
    /** Whether the locals at the loop's head ask to decline, once the path is in the loop. */
    VarkaTerm asked;
    boolean inLoop;
    /** Whether the path was checked to be one that some batch takes. */
    boolean taken;
    /** Whether the path has run {@code prepareOutputValidity}. */
    boolean prepared;
    /** The own methods called, in their order, and what each returned. */
    Map<String, VarkaTerm> called = new LinkedHashMap<>();

    State copy() {
      var s = new State();
      s.pc = pc;
      s.stack = new ArrayList<>(stack);
      s.locals = new TreeMap<>(locals);
      s.facts = new ArrayList<>(facts);
      s.memory = new HashMap<>(memory);
      s.row = row;
      s.asked = asked;
      s.inLoop = inLoop;
      s.taken = taken;
      s.prepared = prepared;
      s.called = new LinkedHashMap<>(called);
      return s;
    }

    Value pop() {
      return stack.removeLast();
    }

    /** The int or the long on top of the stack; the other one, or no number, is refused. */
    VarkaTerm popBits(int width) {
      Value v = pop();
      if (!(v instanceof Bits(var term)) || term.width() != width) {
        throw unknown(v + " where a number of " + width + " bits is read");
      }
      return term;
    }

    void push(VarkaTerm term) {
      stack.add(new Bits(term));
    }
  }

  private static final VarkaTerm ZERO = of(32, 0);

  private final VarkaKernelBatch batch;
  private final Shape shape;
  private final int outputs;
  private final Map<String, Code> codes = new TreeMap<>();
  private final Map<Integer, Value> parameters = new TreeMap<>();
  private final Map<VarkaTerm, Buffer> addresses = new HashMap<>();
  /** The rows of the whole groups, where the loop ends and the epilogue starts. */
  private final VarkaTerm grouped;
  /** Any row, for the drivers. */
  private final VarkaTerm anyRow = new Var("row", 64);
  private final List<Check> checks = new ArrayList<>();
  private final Map<String, Integer> paths = new TreeMap<>();

  // What the walk of one method reads.
  private Code code;
  /** The plan a driver prepares its outputs by, the same on each path that does. */
  private String plan;
  /** Set while the code after the loop is followed for what it answers: its nonzero returns. */
  private List<VarkaTerm> asks;

  private VarkaKernelWalk(byte[] bytes, Kernel kernel) {
    this.batch = new VarkaKernelBatch(kernel);
    this.shape = kernel.shape();
    this.outputs = kernel.outputs().size();
    this.grouped = and(batch.rows, of(32, -shape.lanes()));
    for (Array array : Array.values()) {
      batch.buffers(array).forEach(b -> addresses.put(b.address(), b));
    }
    for (MethodModel m : ClassFile.of().parse(bytes).methods()) {
      if (!m.methodName().equalsString("<init>")) {
        var at = new ArrayList<Instruction>();
        var labels = new HashMap<Label, Integer>();
        m.code().orElseThrow().forEach(e -> {
          if (e instanceof Instruction i) {
            at.add(i);
          } else if (e instanceof LabelTarget t) {
            labels.put(t.label(), at.size());
          } else if (e instanceof ExceptionCatch) {
            throw unknown("the exception handler of " + m.methodName());
          }
        });
        codes.put(m.methodName().stringValue(), new Code(m.methodName().stringValue(), at, labels));
        if (m.methodName().equalsString("run")) {
          parameters(m.methodTypeSymbol().parameterList());
        }
      }
    }
  }

  private void parameters(List<ClassDesc> types) {
    var arrays = new ArrayList<>(List.of(Array.values()));
    if (types.size() == Array.values().length) {
      arrays.remove(Array.LONGS);
    }
    var expected = new ArrayList<>(arrays.stream().map(a -> width(a) == 32 ? "int[]" : "long[]")
        .toList());
    expected.add("int");
    if (!types.stream().map(ClassDesc::displayName).toList().equals(expected)) {
      throw unknown("a kernel of " + types);
    }
    parameters.put(0, new Token(Kind.THIS, ""));
    arrays.forEach(a -> parameters.put(parameters.size(), new Entry(a)));
    parameters.put(parameters.size(), new Bits(batch.rows));
  }

  /** The bits of an array's entry. */
  private static int width(Array array) {
    return array == Array.NULLS || array == Array.INTS ? 32 : 64;
  }

  /** What proves that {@code bytes}, a class emitted for the kernel, computes it on every batch. */
  static List<Check> checks(byte[] bytes, Kernel kernel) {
    var walk = new VarkaKernelWalk(bytes, kernel);
    walk.kernel();
    return walk.checks;
  }

  // -------------------------------------------------------------------------------------------
  // The kernel's methods.
  // -------------------------------------------------------------------------------------------

  private void kernel() {
    var walked = new TreeSet<String>();
    for (String driver : walk("run", batch.contract(), walked)) {
      plan = null;
      var facts = new ArrayList<>(batch.contract());
      if (driver.endsWith("Dense")) {
        batch.nulls.forEach(c -> facts.add(eq(c, ZERO)));
      }
      for (String body : walk(driver, facts, walked)) {
        walk(body, facts, walked);
      }
    }
    if (!walked.equals(codes.keySet())) {
      throw new IllegalArgumentException("walked " + walked + " of " + codes.keySet());
    }
  }

  /** Follows a method on every path, and gives the own methods it calls. */
  private TreeSet<String> walk(String method, List<VarkaTerm> facts, TreeSet<String> walked) {
    if (!walked.add(method)) {
      throw new IllegalArgumentException(method + " is called twice");
    }
    code = codes.get(method);
    var s = new State();
    s.locals.putAll(parameters);
    s.facts.addAll(facts);
    if (method.startsWith("epilogue")) {
      group(s, grouped);
    }
    var called = new TreeSet<String>();
    follow(s, called);
    return called;
  }

  private void claim(State s, String what, VarkaTerm holds) {
    var broken = new ArrayList<>(s.facts);
    broken.add(not(holds));
    check(what, "unsat", broken);
  }

  private void check(String what, String verdict, List<VarkaTerm> asserted) {
    if (asks == null) {
      checks.add(new Check(code.name() + " path " + paths.getOrDefault(code.name(), 0) + ": "
          + what, verdict, asserted));
    }
  }

  private void follow(State s, TreeSet<String> called) {
    int back = code.back();
    while (true) {
      if (s.pc == code.at().size()) {
        throw new IllegalArgumentException("a path runs off the end of " + code.name());
      }
      if (back >= 0 && asks == null) {
        if (s.pc == code.head() && !s.inLoop) {
          enter(s);
        } else if (s.inLoop && s.pc > back) {
          leave(s);
        }
      }
      Instruction i = code.at().get(s.pc);
      if (i instanceof ReturnInstruction) {
        if (!i.opcode().name().equals("IRETURN")) {
          throw unknown(i.opcode());
        }
        returned(s, s.popBits(32));
        called.addAll(s.called.keySet());
        end(s);
        return;
      }
      if (!(i instanceof BranchInstruction b)) {
        s.pc++;
        step(s, i);
        continue;
      }
      VarkaTerm taken = condition(s, b);
      int target = code.target(b);
      if (s.pc == back) {
        if (!s.inLoop) {
          throw new IllegalArgumentException("a way into the loop of " + code.name()
              + " past its head");
        }
        if (!taken.equals(TRUE)) {
          throw new IllegalArgumentException("a jump back under a condition in " + code.name());
        }
        repeated(s);
        end(s);
        return;
      }
      if (!taken.equals(TRUE) && !taken.equals(FALSE)) {
        State other = s.copy();
        other.facts.add(taken);
        other.pc = target;
        follow(other, called);
        s.facts.add(not(taken));
        s.pc++;
      } else {
        s.pc = taken.equals(TRUE) ? target : s.pc + 1;
      }
    }
  }

  private void taken(State s) {
    if (!s.taken) {
      check("some batch takes the path", "sat", List.copyOf(s.facts));
      s.taken = true;
    }
  }

  private void end(State s) {
    taken(s);
    if (asks == null) {
      paths.merge(code.name(), 1, Integer::sum);
    }
  }

  // -------------------------------------------------------------------------------------------
  // The loop.
  // -------------------------------------------------------------------------------------------

  /** The local that counts the rows: the one the loop's head loads first. */
  private int counter() {
    return ((LoadInstruction) code.at().get(code.head())).slot();
  }

  private VarkaTerm counted(State s) {
    if (!(s.locals.get(counter()) instanceof Bits(var term)) || term.width() != 32) {
      throw unknown("a loop of " + code.name() + " that counts by no int");
    }
    return term;
  }

  /** Whether the code after the loop answers with a decline, from these locals. */
  private VarkaTerm asksToDecline(Map<Integer, Value> locals) {
    var s = new State();
    s.locals.putAll(locals);
    s.pc = code.exit();
    asks = new ArrayList<>();
    follow(s, new TreeSet<>());
    VarkaTerm asked = any(asks);
    asks = null;
    return asked;
  }

  /** What is taken as given of the counter at the loop's head, so what each turn has to give. */
  private Map<String, VarkaTerm> head(VarkaTerm i) {
    var facts = new LinkedHashMap<String, VarkaTerm>();
    facts.put("is not negative", le(ZERO, i));
    facts.put("is not past the whole groups", le(i, grouped));
    facts.put("starts a group", eq(and(i, of(32, shape.lanes() - 1)), ZERO));
    return facts;
  }

  /** The cut carries the locals and one group's memory, so nothing else may cross it. */
  private void nothingElse(State s, String where) {
    if (!s.stack.isEmpty()) {
      throw new IllegalArgumentException("a value on the stack " + where + " of " + code.name());
    }
  }

  /** Cuts the loop: from here the path is at any group, and what the loop changes is unknown. */
  private void enter(State s) {
    nothingElse(s, "before the loop");
    if (s.row != null) {
      throw new IllegalArgumentException("a loop inside the group of " + code.name());
    }
    VarkaTerm first = counted(s);
    claim(s, "the loop starts at row 0", eq(first, ZERO));
    head(first).forEach((what, holds) -> claim(s, "the first row " + what, holds));
    claim(s, "nothing asks to decline before the loop", not(asksToDecline(s.locals)));
    for (int k = code.head(); k < code.back(); k++) {
      if (code.at().get(k) instanceof StoreInstruction store) {
        int slot = store.slot();
        s.locals.computeIfPresent(slot, (key, v) -> switch (v) {
          case Bits b -> new Bits(new Var("carried" + slot, b.term().width()));
          case Lanes l -> new Lanes(VarkaKernelBatch.unknowns("carried" + slot, l.terms().size(),
              l.terms().get(0).width()));
          default -> null;
        });
      }
    }
    var i = new Var("i", 32);
    s.locals.put(counter(), new Bits(i));
    s.facts.addAll(head(i).values());
    s.asked = asksToDecline(s.locals);
    s.inLoop = true;
    group(s, i);
  }

  private void leave(State s) {
    if (s.pc != code.exit()) {
      throw new IllegalArgumentException("two ways out of the loop of " + code.name());
    }
    nothingElse(s, "at the end of the loop");
    if (!addresses.values().stream().allMatch(b -> s.memory.get(b).equals(before(b)))) {
      throw new IllegalArgumentException("a store before the way out of the loop of "
          + code.name());
    }
    claim(s, "the loop ends after the last whole group", eq(s.row, grouped));
    s.inLoop = false;
    s.row = null;
  }

  /** The end of the loop's body: a group is done, and the head's facts hold of the next. */
  private void repeated(State s) {
    nothingElse(s, "at the jump back");
    VarkaTerm next = counted(s);
    claim(s, "the next row is a group on", eq(next, add(s.row, of(32, shape.lanes()))));
    head(next).forEach((what, holds) -> claim(s, "the next row " + what, holds));
    groupIsDone(s, s.asked, asksToDecline(s.locals));
  }

  private void returned(State s, VarkaTerm result) {
    VarkaTerm declined = not(eq(result, ZERO));
    if (asks != null) {
      var taken = new ArrayList<>(s.facts);
      taken.add(declined);
      asks.add(all(taken));
    } else if (code.name().startsWith("run")) {
      driven(s, declined);
    } else if (code.name().startsWith("epilogue")) {
      groupIsDone(s, FALSE, declined);
    } else if (s.inLoop) {
      throw new IllegalArgumentException("a return inside the loop of " + code.name());
    } else if (s.asked == null) {
      claim(s, "the loop is skipped only with no whole group", le(grouped, ZERO));
      claim(s, "a skipped loop declines nothing", not(declined));
    } else {
      // The head's locals were asked; the way out may have changed them.
      claim(s, "the loop answers what its head asks", eq(declined, s.asked));
    }
  }

  // -------------------------------------------------------------------------------------------
  // A group of rows.
  // -------------------------------------------------------------------------------------------

  /** The bits of the group's rows, from the bytes of a bitmap that hold them. */
  private List<VarkaTerm> bits(State s, List<VarkaTerm> bytes) {
    return IntStream.range(0, shape.lanes()).mapToObj(j -> VarkaTerm.bit(
        lshr(word(bytes), and(signExtend(s.row, 64), of(64, 7))), j)).toList();
  }

  private static VarkaTerm word(List<VarkaTerm> bytes) {
    return VarkaTerm.zeroExtend(VarkaTerm.concat(VarkaTerm.reversed(bytes)), 64);
  }

  private List<VarkaTerm> before(Buffer b) {
    return b.isBitmap() ? VarkaKernelBatch.unknowns(b.named(), shape.maskBytes(), 8)
        : VarkaKernelBatch.unknowns(b.named(), shape.lanes(), shape.laneBits());
  }

  /** Puts the path at the group that starts at {@code row}, which no store has reached. */
  private void group(State s, VarkaTerm row) {
    s.row = row;
    addresses.values().forEach(b -> s.memory.put(b, before(b)));
    for (int j = 0; j < shape.lanes(); j++) {
      List<VarkaTerm> old = new ArrayList<>();
      for (Buffer b : batch.buffers(Array.OUT_VALID)) {
        old.add(bits(s, before(b)).get(j));
      }
      List<VarkaTerm> prepared = prepared(old, columnBits(s, j), rowOf(s, j));
      for (int o = 0; o < old.size(); o++) {
        s.facts.add(eq(old.get(o), prepared.get(o)));
      }
    }
  }

  private VarkaTerm rowOf(State s, int lane) {
    return add(signExtend(s.row, 64), of(64, lane));
  }

  private List<VarkaTerm> columnBits(State s, int lane) {
    return batch.buffers(Array.VALID).stream().map(b -> bits(s, before(b)).get(lane)).toList();
  }

  /**
   * The group's rows below n are what the trees mean, no other row changed, and the kernel asks to
   * decline when a row of the group must and only when one may, or when it asked {@code before}.
   */
  private void groupIsDone(State s, VarkaTerm before, VarkaTerm after) {
    var must = new ArrayList<>(List.of(before));
    var may = new ArrayList<>(List.of(before));
    int lanes = shape.lanes();
    List<VarkaTerm> live = IntStream.range(0, lanes)
        .mapToObj(j -> lt(rowOf(s, j), batch.longRows)).toList();
    for (int o = 0; o < outputs; o++) {
      var past = new ArrayList<VarkaTerm>();
      var data = new Buffer(Array.OUT, o);
      var bitmap = new Buffer(Array.OUT_VALID, o);
      List<VarkaTerm> oldBits = bits(s, before(bitmap));
      List<VarkaTerm> newBits = bits(s, s.memory.get(bitmap));
      for (int j = 0; j < lanes; j++) {
        Answer row = batch.answer(o, columnBits(s, j), stored(j));
        must.add(all(live.get(j), row.mustDecline()));
        may.add(all(live.get(j), row.mayDecline()));
        VarkaTerm stored = s.memory.get(data).get(j);
        // A claim a lane: Z3 can give up on sixteen lanes at once.
        claim(s, "output " + o + " is valid when lane " + j + "'s row is",
            any(not(live.get(j)), eq(newBits.get(j), row.valid())));
        VarkaTerm right = any(not(live.get(j)), not(row.valid()), eq(stored, row.value()));
        Map<String, VarkaTerm> cases = batch.cases(o, columnBits(s, j), stored(j));
        if (cases.size() > 1) {
          claim(s, "output " + o + "'s row in lane " + j + " is one of the cases",
              any(List.copyOf(cases.values())));
        }
        for (var one : cases.entrySet()) {
          claim(s, "output " + o + " has the right value in lane " + j + one.getKey(),
              any(not(one.getValue()), right));
        }
        past.add(any(live.get(j), all(eq(stored, before(data).get(j)),
            any(not(newBits.get(j)), oldBits.get(j)))));
      }
      claim(s, "output " + o + " is not written past the batch", all(past));
      VarkaTerm others = VarkaTerm.xor(of(64, -1), VarkaTerm.shl(
          of(64, (1L << lanes) - 1), and(signExtend(s.row, 64), of(64, 7))));
      claim(s, "output " + o + " keeps the other groups' validity",
          eq(and(word(s.memory.get(bitmap)), others), and(word(before(bitmap)), others)));
    }
    claim(s, "a row that must decline is asked for", any(not(any(must)), after));
    claim(s, "only a row that may decline is asked for", any(not(after), any(may)));
  }

  /** The bit of a row in each output's bitmap once {@code prepareOutputValidity} has run. */
  private List<VarkaTerm> prepared(List<VarkaTerm> old, List<VarkaTerm> read, VarkaTerm row) {
    if (plan == null) {
      throw unknown("the outputs' bitmaps in " + code.name() + ", which nothing prepared");
    }
    return VarkaVectorRules.rule(VarkaKernelBatch.PREPARE).gives()
        .of(shape, batch.preparing(plan, old, read, row));
  }

  private List<VarkaTerm> stored(int lane) {
    return batch.buffers(Array.DATA).stream().map(b -> before(b).get(lane)).toList();
  }

  // -------------------------------------------------------------------------------------------
  // The drivers, seen from any one row.
  // -------------------------------------------------------------------------------------------

  /** The row's bit in each bitmap of an array, before the kernel runs. */
  private List<VarkaTerm> rowBits(Array array) {
    return VarkaKernelBatch.unknowns("row" + array.name().toLowerCase(Locale.ROOT),
        batch.buffers(array).size(), 0);
  }

  /**
   * The end of a driver. It ran one driver, or the loop and then the epilogue, after preparing the
   * outputs, and answers a decline when they do; or it ran none, and the prepared outputs are
   * right as they are, which without a value stored means that every row is null.
   */
  private void driven(State s, VarkaTerm declined) {
    var names = new ArrayList<>(s.called.keySet());
    VarkaTerm asked = any(s.called.values().stream().map(r -> not(eq(r, ZERO))).toList());
    claim(s, "a decline is passed on and none is made up", eq(declined, asked));
    if (names.isEmpty()) {
      List<VarkaTerm> old = rowBits(Array.OUT_VALID);
      List<VarkaTerm> now = s.prepared ? prepared(old, rowBits(Array.VALID), anyRow) : old;
      var right = new ArrayList<VarkaTerm>();
      for (int o = 0; o < outputs; o++) {
        Answer row = batch.answer(o, rowBits(Array.VALID), stored(0));
        right.add(all(not(now.get(o)), not(row.valid()), not(row.mustDecline())));
      }
      claim(s, "a batch no loop runs for is null on every row",
          any(lt(anyRow, of(64, 0)), le(batch.longRows, anyRow), all(right)));
    } else if (code.name().equals("run")) {
      if (names.size() != 1) {
        throw new IllegalArgumentException("run calls " + names);
      }
      if (names.get(0).endsWith("Dense")) {
        claim(s, "the dense body runs only without nulls",
            all(batch.nulls.stream().map(c -> eq(c, ZERO)).toList()));
      }
    } else {
      String body = names.get(0).replaceFirst("loop", "");
      if (!names.equals(List.of("loop" + body, "epilogue" + body)) || !s.prepared) {
        throw new IllegalArgumentException(code.name() + " calls " + names
            + ", not one loop and its epilogue after the outputs are prepared");
      }
    }
  }

  // -------------------------------------------------------------------------------------------
  // The instructions.
  // -------------------------------------------------------------------------------------------

  private static IllegalArgumentException unknown(Object what) {
    return new IllegalArgumentException("the walk does not know " + what);
  }

  private static VarkaTerm condition(State s, BranchInstruction b) {
    String op = b.opcode().name();
    if (op.equals("GOTO") || op.equals("GOTO_W")) {
      return TRUE;
    }
    if (!op.matches("IF(_ICMP)?(EQ|NE|LT|GE|GT|LE)")) {
      throw unknown(op);
    }
    VarkaTerm y = op.startsWith("IF_ICMP") ? s.popBits(32) : ZERO;
    VarkaTerm x = s.popBits(32);
    return switch (op.substring(op.length() - 2)) {
      case "EQ" -> eq(x, y);
      case "NE" -> not(eq(x, y));
      case "LT" -> lt(x, y);
      case "GE" -> le(y, x);
      case "GT" -> lt(y, x);
      default -> le(x, y);
    };
  }

  /** The value an instruction moves, once it is of the type the opcode's first letter names. */
  private static Value typed(Instruction i, Value v) {
    int width = v instanceof Bits(var term) ? term.width() : 0;
    int named = switch (i.opcode().name().charAt(0)) {
      case 'A' -> 0;
      case 'I' -> 32;
      case 'L' -> 64;
      default -> -1;
    };
    if (width != named) {
      throw unknown(i.opcode() + " of " + v);
    }
    return v;
  }

  private void step(State s, Instruction i) {
    switch (i) {
      case LoadInstruction load -> {
        Value v = s.locals.get(load.slot());
        if (v == null) {
          throw unknown("what local " + load.slot() + " holds in " + code.name());
        }
        s.stack.add(typed(load, v));
      }
      case StoreInstruction store -> s.locals.put(store.slot(), typed(store, s.pop()));
      case ConstantInstruction constant -> s.stack.add(switch (constant.constantValue()) {
        case Integer v -> new Bits(of(32, v));
        case Long v -> new Bits(of(64, v));
        case String v -> new Token(Kind.TEXT, v);
        case ConstantDesc v when v == ConstantDescs.NULL -> new Token(Kind.NULL, "");
        case ConstantDesc v -> throw unknown("the constant " + v);
      });
      case StackInstruction stack -> shuffle(s, stack.opcode().name());
      case ConvertInstruction convert when convert.opcode().name().equals("I2L") ->
          s.push(signExtend(s.popBits(32), 64));
      case OperatorInstruction operator -> {
        int width = operator.opcode().name().startsWith("L") ? 64 : 32;
        VarkaTerm y = s.popBits(width);
        VarkaTerm x = s.popBits(width);
        s.push(switch (operator.opcode().name()) {
          case "IADD", "LADD" -> add(x, y);
          case "ISUB", "LSUB" -> VarkaTerm.sub(x, y);
          case "LMUL" -> mul(x, y);
          case "LDIV" -> VarkaTerm.div(x, y);
          case "LAND" -> and(x, y);
          case "IOR", "LOR" -> VarkaTerm.or(x, y);
          case "LXOR" -> VarkaTerm.xor(x, y);
          default -> throw unknown(operator.opcode());
        });
      }
      case ArrayLoadInstruction load -> {
        if (!(s.popBits(32) instanceof VarkaTerm.Const index)
            || !(s.pop() instanceof Entry(var array))
            || !load.opcode().name().equals(width(array) == 32 ? "IALOAD" : "LALOAD")) {
          throw unknown(load.opcode() + " of an unknown entry, or of an array of another type");
        }
        int k = index.value().intValueExact();
        List<VarkaTerm> entries = switch (array) {
          case NULLS -> batch.nulls;
          case INTS, LONGS -> batch.literals(array);
          default -> batch.buffers(array).stream().map(Buffer::address).toList();
        };
        if (k < 0 || k >= entries.size()) {
          throw unknown("entry " + k + " of " + array);
        }
        s.push(entries.get(k));
      }
      case FieldInstruction field when field.opcode().name().equals("GETSTATIC") ->
          s.stack.add(field(field.owner().asSymbol().displayName(), field.name().stringValue()));
      case InvokeInstruction call -> invoke(s, call);
      default -> throw unknown(i);
    }
  }

  private static void shuffle(State s, String op) {
    Value top = s.pop();
    boolean wide = top instanceof Bits b && b.term().width() == 64;
    if (op.equals("DUP") && !wide) {
      s.stack.addAll(List.of(top, top));
      return;
    }
    Value under = s.pop();
    if (wide || under instanceof Bits b && b.term().width() == 64) {
      throw unknown(op + " of a long");
    }
    s.stack.addAll(switch (op) {
      case "DUP2" -> List.of(under, top, under, top);
      case "SWAP" -> List.of(top, under);
      default -> throw unknown(op);
    });
  }

  private String vector() {
    return shape.laneBits() == 64 ? "LongVector" : "IntVector";
  }

  private Value field(String owner, String name) {
    String type = vector();
    return switch (owner + "." + name) {
      case String f when f.equals(type + ".SPECIES_" + shape.laneBits() * shape.lanes()) ->
          new Token(Kind.SPECIES, "");
      case String f when owner.equals("VectorOperators") -> new Token(Kind.OPERATOR, name);
      case "ByteOrder.LITTLE_ENDIAN" -> new Token(Kind.ORDER, "");
      // Never written, and -1: VarkaMaskOfWordSuite.
      case "VarkaMaskGuard.ones" -> new Bits(of(64, -1));
      case "VarkaMaskGuard.OPEN" -> new Bits(new Var("OPEN", 64));
      default -> throw unknown(owner + "." + name);
    };
  }

  // -------------------------------------------------------------------------------------------
  // The calls.
  // -------------------------------------------------------------------------------------------

  private void invoke(State s, InvokeInstruction call) {
    var type = call.typeSymbol();
    int count = type.parameterCount() + (call.opcode().name().equals("INVOKESTATIC") ? 0 : 1);
    var from = s.stack.subList(s.stack.size() - count, s.stack.size());
    var arguments = List.copyOf(from);
    from.clear();
    for (int k = 0; k < type.parameterCount(); k++) {
      number(type.parameterType(k), arguments.get(count - type.parameterCount() + k));
    }
    String method = call.name().stringValue();
    if (codes.containsKey(method) && arguments.get(0) instanceof Token(var kind, _)
        && kind == Kind.THIS) {
      if (!arguments.equals(List.copyOf(parameters.values()))) {
        throw unknown("a call of " + method + " with other arguments than the kernel's");
      }
      var result = new Var("answer." + method, 32);
      if (s.called.put(method, result) != null) {
        throw unknown("a second call of " + method);
      }
      s.push(result);
      return;
    }
    String owner = call.owner().asSymbol().displayName();
    if (owner.matches("[A-Z][a-z]+Vector") && !owner.equals(vector())) {
      throw unknown("a call of " + owner + " at the lanes of " + vector());
    }
    String operator = arguments.stream()
        .filter(a -> a instanceof Token t && t.kind() == Kind.OPERATOR)
        .map(a -> ((Token) a).text()).findFirst().orElse(null);
    String name = VarkaVectorRules.call(call.owner().asSymbol(), method, type, operator);
    if (name.equals(VarkaKernelBatch.PREPARE)) {
      prepare(s, arguments);
    } else {
      ruled(s, name, type.returnType(), arguments);
    }
  }

  /** Refuses a number of another width than its type in a call has. */
  private static void number(ClassDesc type, Value v) {
    int width = switch (type.displayName()) {
      case "int" -> 32;
      case "long" -> 64;
      default -> 0;
    };
    if (width != (v instanceof Bits(var term) ? term.width() : 0)) {
      throw unknown(v + " as " + type.displayName());
    }
  }

  /** What a rule gives, once the claims are made that it may be used here. */
  private List<VarkaTerm> use(State s, String name, List<List<VarkaTerm>> operands) {
    Rule rule = VarkaVectorRules.rule(name);
    // One claim each: Z3 gives up on eight lanes' bounds at once.
    List<VarkaTerm> required = rule.requires().of(shape, operands);
    for (int k = 0; k < required.size(); k++) {
      claim(s, name + " has what it requires, " + k, required.get(k));
    }
    claim(s, name + " has what its caller promises", all(rule.promises().of(shape, operands)));
    return rule.gives().of(shape, operands);
  }

  private void ruled(State s, String name, ClassDesc type, List<Value> arguments) {
    var operands = new ArrayList<List<VarkaTerm>>();
    Segment memory = null;
    for (int k = 0; k < arguments.size(); k++) {
      switch (arguments.get(k)) {
        case Bits b -> operands.add(List.of(b.term()));
        case Lanes l -> operands.add(l.terms());
        case Segment m -> {
          taken(s);
          if (memory != null) {
            throw unknown(name + ", which uses two segments");
          }
          memory = m;
          if (s.row == null) {
            throw unknown("a use of " + m.buffer().named() + " outside a group of rows");
          }
          operands.add(s.memory.get(m.buffer()));
          operands.add(List.of(m.size()));
          if (!(arguments.get(k + 1) instanceof Bits(var offset))) {
            throw unknown(name + ", which has no offset after its segment");
          }
          VarkaTerm row = signExtend(s.row, 64);
          claim(s, name + " is at the group's first row of " + m.buffer().named(),
              eq(offset, m.buffer().isBitmap() ? row
                  : mul(row, of(64, shape.laneBits() / 8))));
        }
        case Token t when t.kind() == Kind.TEXT -> operands.add(VarkaKernelBatch.text(t.text()));
        case Token t when t.kind() != Kind.NULL && t.kind() != Kind.THIS -> { }
        case Entry a when a.array() == Array.NULLS -> operands.add(batch.nulls);
        case Value v -> throw unknown(name + " of " + v);
      }
    }
    if (type.displayName().equals("MemorySegment")) {
      Buffer buffer = addresses.get(operands.get(0).get(0));
      if (buffer == null) {
        throw unknown("the address of a segment");
      }
      VarkaTerm size = use(s, name, operands).get(1);
      claim(s, "the segment of " + buffer.named() + " is inside it",
          le(size, batch.capacity(buffer)));
      s.stack.add(new Segment(buffer, size));
      return;
    }
    List<VarkaTerm> result = use(s, name, operands);
    switch (type.displayName()) {
      case "void" -> {
        if (memory == null || !memory.buffer().isOutput()) {
          throw unknown(name + ", which writes no output");
        }
        s.memory.put(memory.buffer(), result);
      }
      case "long", "int" -> {
        var number = new Bits(result.get(0));
        number(type, number);
        s.stack.add(number);
      }
      case "boolean" -> s.push(ite(result.get(0), of(32, 1), ZERO));
      default -> s.stack.add(new Lanes(result));
    }
  }

  private void prepare(State s, List<Value> arguments) {
    if (!(arguments.get(3) instanceof Token(var kind, var text)) || kind != Kind.TEXT
        || !arguments.equals(List.of(new Entry(Array.OUT_VALID), new Entry(Array.VALID),
            new Entry(Array.NULLS), arguments.get(3), new Bits(batch.rows)))
        || plan != null && !plan.equals(text) || s.prepared || !s.called.isEmpty()) {
      throw unknown("a call of prepareOutputValidity with " + arguments);
    }
    plan = text;
    s.prepared = true;
    use(s, VarkaKernelBatch.PREPARE,
        batch.preparing(text, rowBits(Array.OUT_VALID), rowBits(Array.VALID), anyRow));
  }
}
