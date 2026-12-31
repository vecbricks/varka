# VARKA-876: A trial: three nodes described once, for the vector, the row and the solver

*Planned on 1 January 2027 on the owner's word of that day. The plan stands alone: a builder needs
this file, 3.7 of `PLAN.md`, `sql/varka/proofs/java.smt2` and the repository's `AGENTS.md` files.
Row AA of `PLAN.md`. Code was read at `680609c30e3`. Nothing was compiled or run.*

One part, a trial, all of it in the test tree. Its answer is a table of numbers and a yes or a no.

## 1. Where this came from

The owner's list of questions of 31 December 2026, number 36, answered (a) on 1 January 2027: "one
interface of operations (vector, scalar, solver), a trial on three nodes". There was a line about it
in that list and nothing in a scope document, so this file is its first note.

## 2. The admission check, done

1. **A node has three descriptions by hand.** The lowering writes its vector code
   (`VarkaVectorWalk.emitIntArith`, `:1406`). `VarkaReference` computes a row in Java, by a `switch`
   over the records (1,743 lines). `VarkaSmtNodes` gives the solver its meaning, or a reason for
   having none (561 lines).
2. **They are checked against each other already**: the fuzzers compare kernels with the reference;
   proofs compare the solver's form with what the compiler builds. So the gain is not a check that
   is missing. It is one place to write a node, a meaning for the nodes that the solver has none
   for, and a scalar kernel nearly for free.
3. **The three differ on purpose in places.** A checked sum tests its overflow in vector code by the
   signs of the operands and the result, and in the solver's form by the exact sum's range. Those
   are two sayings of one fact. If one description made both, that proof would have nothing to
   compare.
4. **Three nodes that differ in what is hard:**

   | node | what is hard | its solver's form today |
   | :--- | :--- | :--- |
   | `IntArith(ADD, FAIL)` on ints | a decline; the overflow's test | the exact sum and its range |
   | `Greatest` on ints | valid where *one* operand is | written |
   | `ConstDivide` on longs, by 60 | its best code depends on the machine and on a bound | refused; `long_divide.smt2` stands beside it |

## 3. The design

### 3.1 The operations and the description

```java
/** The steps a node is made of. L: a lane's value; C: a condition of a lane. */
interface Ops<L, C> {
  L literal(long value);  L add(L a, L b);  L sub(L a, L b);  L mul(L a, L b);
  L shift(Shift kind, L a, int by);  L bits(Bits kind, L a, L b);
  C compare(Cmp kind, L a, L b);  C and(C a, C b);  C or(C a, C b);  C not(C a);
  L choose(C c, L yes, L no);
  C addOverflows(L a, L b, L sum);        // one step with a best code of its own
  L divide(L a, long by, long bound);     // the same: |a| < bound is the caller's claim
}
/** A lane's outcome, as in VarkaSmtNodes: a decline, a null, a value. */
record Out<L, C>(C decline, C valid, L data) {}
/** One node, once. */
interface Described { <L, C> Out<L, C> of(Ops<L, C> ops, List<Out<L, C>> children); }
```

`addOverflows` and `divide` are steps and not made of others, since their best code is a matter of
the machine. **Each such step is a small copy of today's problem**: three descriptions of one thing.
The trial counts them. If most nodes need one, the idea moves the work and does not remove it.

### 3.2 The three implementations

- **`VectorOps`** writes bytecode with the Class-File API, with a `L` that stands for a value on the
  stack or in a local.
- **`ScalarOps`** writes bytecode for one row in a loop, `long` or `int` locals.
- **`SolverOps`** builds `VarkaSmtTerm`s in `java.smt2`'s operators.

### 3.3 The comparison

| | against | equal means |
| :--- | :--- | :--- |
| the vector code | the kernel that the emitter makes today of the one node, dense and masked | the same instructions in the same order, local numbers renamed |
| the scalar code | `VarkaReference`, and Spark's own expression | the same outcome for a million drawn rows and all pairs of 40 edge values, with nulls |
| the solver's form | the hand-written template of `VarkaSmtNodes`; for the division, the claims of `long_divide.smt2` | `unsat` for a difference in decline, validity and data, with z3 and cvc5 |

**`VarkaReference` stays written by hand, whatever the answer.** A check that comes from the same
description as the kernel would repeat its mistakes. The planted fault of section 5 shows that.

### 3.4 The rule

**Yes** if, for all three nodes: the vector code is equal, or a difference is named and is no slower
by the operator census; the scalar code agrees; the solvers accept the form or, for the division,
get no further than today; and the three descriptions together with their share of the operations
have fewer lines than the nine hand-written pieces they stand for.

**No** otherwise. **The trial stops** after one pull request and one correction. It stops at once if
a node needs a special case in more than one of its steps that only one implementation understands.

**After a yes nothing is built by itself.** The owner gets the table, an estimate for the other
nodes by their kinds of steps, and the question whether rows 832 (the lowerings) and 877 (the tests,
the reference, the solver's side) are planned again. A fourth node needs the owner's word. After a
no section 9 says which step failed, and the code of the trial goes, but for what a test uses.

### 3.5 What is deliberately unchanged

Everything in main. The scalar code runs in this trial's tests only. Whether scalar code of Varka's
ever replaces Catalyst's code generation is decided later by the owner, and this row says nothing
about it.

### 3.6 Registered op counts

None: no kernel changes.

## 4. Files

| file | what |
|---|---|
| `describe/Ops.java`, `Described.java`, `DescribedNodes.java` (tests, new) | 3.1 |
| `describe/VectorOps.java`, `ScalarOps.java`, `SolverOps.java` (tests, new) | 3.2 |
| `VarkaDescribedNodesSuite.java` (test, new) | section 5 |
| `sql/varka/plans/m11/results/VARKA-876-one-description.md` (new) | the table of 3.4 |

A new package `describe` under the test tree's `codegen/varka`. No option, no document for users.

## 5. Tests, and what each is for

- **"the vector code is today's"**: per node, dense and masked, at three widths. *Planted*: the
  operands of a subtraction exchanged must show.
- **"a row says what the reference says"**: per node, counts of rows, nulls and declines, each over
  0.
- **"the solver sees the same node"**: the checks of 3.3 in a generated file that is not committed
  among the proofs, run by the proof job of the pull request.
- **"a mistake in the description is seen"**: `greatest` described with `and` for `or` in its
  validity: the vector and the scalar code agree with each other and are both wrong, and the
  comparison with `VarkaReference` fails. This is why the reference stays by hand.

## 6. The measurement

Lines, counted by the script of the size check, for each node and each of its three pieces, today
and in the trial; the steps with a code of their own; the time of both solvers. No benchmark: the
vector code is equal, or 3.4 names the difference.

### 6.1 Predictions, registered before the run

1. The sum and `greatest` give a yes in all three columns.
2. The division gives equal vector code only because `divide` is one step, and the solver gets no
   form that it did not have.
3. The three nodes together save lines only if the operations are not counted. They pay from about
   ten nodes on.
4. Over the whole table of kinds, a step of its own is needed for a third of the nodes: calendar,
   decimals of two words, zones and the functions of `Math`.

## 7. Risks

1. **It looks better than it is**, as three small nodes were chosen by its author. The estimate by
   kinds of steps in 3.4 is there for that.
2. **It grows.** The stop rule is the owner's, and the lead holds the builder to it.

## 8. Sequencing

| part | what | counted lines | waits for | beside |
| :--- | :--- | ---: | :--- | :--- |
| 876 | the trial | about 850 | milestones 9 and 10 closed | 845, 827 |

Its answer is read before 832a and before row 877 is planned in detail. It holds up no other row: if
it is late, they go on by their plans.

### 8.1 The build sheet

- **Title:** `[VARKA-876] Try to describe a node once for vector, row and solver`
- **Branch:** `varka-876-one-description`, from master. **Builder:** Opus-class.
- **Size:** operations 90, the three implementations 380, nodes 60, suite 260, results, row 60.

**B0.** Structure (any other answer: stop and report):

1. `git grep -n 'case IntArith n\|case Greatest n\|case ConstDivide' -- '*VarkaVectorWalk.java'`
   shows the three lowerings. If row 832 has turned them already, the vector code is compared all
   the same.
2. `git grep -n 'record Outcome' -- '*VarkaSmtNodes.java'` shows the three parts of an outcome.

Steps: the operations and the scalar implementation first, since they show at once what a node
needs; the solver's; the vector's; the planted fault; the counts; the table; section 9.

## 9. Outcome

Not started.
