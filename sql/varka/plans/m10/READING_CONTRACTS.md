# Reading for the verification items: contracts on the generated code

Read on 26 December 2026 at the owner's request, after `READING_RATTLE.md`: can the emitter write a
contract for each kernel it generates, and a checker prove the kernel's bytecode against it? Two
papers were read, and a small checker was tried on five kernels the emitter wrote.

| paper | read |
| :--- | :--- |
| Paganoni and Furia, "Verifying Functional Correctness Properties At the Level of Java Bytecode", FM 2023, `arxiv.org/abs/2409.20071` | sections 3 to 6 |
| van den Haak and others, "HaliVer: Deductive Verification and Scheduling Languages Join Forces", `arxiv.org/abs/2401.10778` | sections 1, 4 and 6, parts of 3 and 5 |

Every claim carries how it was checked: **[R]** read in the paper, its tool's README or repository
page, **[V]** read in Varka's record or sources, **[M]** measured for this note, **[I]** this note's
inference.

**The boundary.** The owner set it on 26 December 2026: prove the vectorized code Varka generates,
down to its Vector API calls. The API's documented behaviour enters as assumptions, and the JVM
below it is trusted.

## 1. ByteBack: contracts on Java bytecode

A user writes `@Require`, `@Ensure` and `invariant(...)` in Java source; the compiled bytecode keeps
them, and the tool translates both to Boogie, which asks Z3 [R]. A loop is found by its head, back
jump and exit; the invariant is asserted before the loop and at the back jump, and assumed in the
body and after the exit [R]. The paper verifies 40 programs averaging 81 lines of bytecode, in 1.4
seconds of Boogie each [R].

It does not fit Varka as it is:

* **Integers have no overflow.** Every integer type becomes a mathematical integer, so the tool
  "may miss overflow" [R]. The README's example proves that the `int` sum of two non-negative
  arguments is non-negative [R], which Java's wrap-around refutes [I]. A kernel's wrap, narrowing
  and multiply-high are what Varka has to prove [I].
* **Frames are coarse**: the inferred frame is nothing or the whole heap, and a finer one is written
  by hand as postconditions [R], where a kernel's contract must say which buffer it writes [I].
* **The tool's licence is GPL-3.0** [R], so its code cannot be copied into Varka; its method is
  published and can be followed [I].

## 2. HaliVer: contracts carried through a code generator

Halide generates optimised C from an algorithm and a schedule. HaliVer takes the contract from the
algorithm, carries it through the generator to the C code, adds the loop invariants and memory
permissions itself, and proves the C with VerCors [R]. This is the shape asked about here, and the
paper gives its reason for not proving the compiler: a large first cost, and more for each change
[R].

* Memory safety was proved for 21 of 23 optimised programs with no annotation, and functional
  correctness for 19 of 20 from the user's few lines of contract, each within ten minutes [R].
  Annotating the C by hand would take at least ten times as much [R].
* An intermediate annotation transformed wrongly fails to verify; the top-level contract's own
  transformation is not proved, and rests on staying close to what the user wrote [R].
* **Vectorised code is not supported**, since VerCors cannot verify it; it is named as future work
  [R]. No reading so far found a tool that does this for vector kernels [I].
* **Some verdicts change from run to run**, and one failure is suspected to come from quantifiers
  the solver instantiates too often [R].

## 3. What a kernel's contract would say

For a nullable `a + b` over `int` with ANSI off [I]:

```
requires  the inputs and the output hold n rows; the output overlaps no input;
          the output's validity starts as the kernel's helper prepared it
ensures   the batch was handed back to Spark's row engine, or for every row i < n:
            valid(out, i) = valid(a, i) and valid(b, i)
            valid(out, i) implies out[i] = wrap(a[i] + b[i])
loop      rows [0, i) meet the ensures clause; i is a multiple of the group's rows
```

With ANSI on, `ensures` also says that no live row overflowed. Three rules follow [I]:

1. **`ensures` comes from the reference semantics, never from the emitter.** Otherwise one fault
   writes the wrong code and the contract that excuses it. The loop fact may come from the emitter,
   because the checker proves it.
2. **No "for every row" reaches the solver.** The checker proves one group at a symbolic index, and
   that the step writes only that group's rows, so earlier rows stay right. This keeps quantifiers
   out of the query, one suspected source of HaliVer's trouble.
3. **Contracts are not calls inside the class**, so a kernel's bytes, which `emitted_bytes.json`
   pins, do not change.

Varka's helpers, such as `VarkaVectorSupport`'s, get contracts of their own, proved once and assumed
at each call.

## 4. A checker over emitted kernels, tried for an afternoon

Item 90 names the risk that decides it: multiplies prove over integers, null masks over bits, and
each encoding fails on the other's half. A prototype of about 470 lines of Python was written to see
it on real classes [M]. It is not in the repository.

**What it reads.** `VarkaEmitDump --class-file` wrote the class the emitter makes for an expression
under the default options, at 16 `int` lanes, and `javap -c -p` listed it. Nothing was added to the
emitter.

**What it does** [M]:

* It runs each method symbolically, a term a lane, and forks on every case of the columns' null
  counts: no nulls, some, all.
* It cuts the loop at its head and proves one group at a symbolic row. The loop's fact about
  declining needs no annotation: "a decline has been asked for" is what the code after the loop
  would return, so the checker derives it from that code.
* It compares each lane with a reference written from the expression's meaning, for the value, the
  validity bit and the decline, and checks that each load and store is at the group's own rows and
  in bounds, that the leftover rows are handled, and that `run` calls the right bodies.
* It asks Z3 5.1.0 and cvc5 1.4.1, over bits or integers, trying integers first where the reference
  divides.

**What it proved** [M], on the laptop:

| expression | goals | result |
| :--- | ---: | :--- |
| `i + j`, declining on overflow | 756 | both solvers, all goals |
| `if(i > j, i, j)` | 700 | both solvers, all goals |
| `date_add(d, 7)`, for any constant in place of 7 | 158 | both solvers, all goals |
| `greatest(i, j)` and `i - j` in one kernel | 1215 | both solvers, all goals |
| `dayofweek(d)` | 120 | 86 goals by both, 34 by only one of the two |

The first four took under a minute each and `dayofweek` just under three.

**The risk, met and passed once.** `dayofweek` divides by 7 with a fold, a multiply and a shift.
Over bits both solvers ran out of 50 seconds on its arithmetic alone; over integers cvc5 proves it
in 0.2 seconds and Z3 in 2. Inside the kernel either solver may stall on a query the other proves at
once, and which one does changes with the facts around it: section 2's instability, for a query
with no quantifier.

**What it found** [M]:

* A null row holding a far date makes `date_add` decline. That is VARKA-379's choice, "slower, never
  wrong" [V], found again from the bytecode. So a contract needs two decline clauses: when a kernel
  must decline and when it may.
* The `if` kernel computes the word of rows whose condition is false and never reads it.

**How far to trust the checker.** One instruction of two kernels was changed at a time, 264 changes
in all, such as `and` to `or` or `>` to `>=` [M]. The first sweep found two holes in the checker: it
did not look at the value returned for an empty batch, nor at the length given to a bitmap's
segment. With both closed it refuses 220: a solver finds the broken goal for 195, and the
checker's own rules stop the other 25, such as an output never written or an array read past its
end. The 44 it accepts were read by hand, and each leaves the answer as it is [I]: an empty batch or
an empty tail taking the longer way, a value never read, a flag that only matters when every row is
null, `>=` where equal values give the same answer, and an `or` for an `xor` whose extra bits the
kernel's next steps already hold.

**What it assumes** [I]. The reference is written by hand over the IR the emitter's log prints:
Spark's rules for each operation and, for `date_add`, the IR's own range guard, which both decline
clauses take their bounds from. Section 3 asks for Varka's reference evaluator, and the two were not
compared. Each column's null count agrees with its bitmap. The Vector API's and
`VarkaVectorSupport`'s methods do what their documentation says, the outputs overlap neither an
input nor each other, every buffer holds n rows, `VarkaMaskGuard.ones` is all ones, and a batch has
at most 2^31 - 17 rows. The rules for the methods, and the translation of a query into integers, are
written by hand and were not tested.

**What it does not show**: 256 bits, and 128, where a group is half a validity byte; long,
double and narrow lanes; `convertShape` and the other calls that move values between lanes; kernels
of many expressions; the step from Spark's expression to Varka's IR. The integer arithmetic of
`month(d)` or of a decimal division is harder than any of the five.

A single lane of the hand-written step that came before the prototype, `a` divided by the constant
1000 as Java divides plus `b`, shows the style. `unsat` means that no input breaks the contract, and
`bvor` for `bvand` turns the answer to `sat`:

```lisp
(set-logic ALL)
; Java's int and long wrap-around, as in proofs/java.smt2.
(define-fun wrap ((v Int)) Int (- (mod (+ v 2147483648) 4294967296) 2147483648))
(define-fun lwrap ((v Int)) Int
  (- (mod (+ v 9223372036854775808) 18446744073709551616) 9223372036854775808))
(define-fun jdiv1000 ((x Int)) Int (ite (>= x 0) (div x 1000) (- (div (- x) 1000))))
(declare-const VA (Array Int (_ BitVec 8))) ; validity bytes of a and b
(declare-const VB (Array Int (_ BitVec 8)))
(declare-const A (Array Int Int))           ; values, a row an entry
(declare-const B (Array Int Int))
(declare-const k Int)                       ; requires: one whole group, rows 8k to 8k + 7
(assert (>= k 0))
(define-fun r () Int (+ (* 8 k) 7))         ; the row of lane 7
(assert (<= (- 2147483648) (select A r) 2147483647))
(assert (<= (- 2147483648) (select B r) 2147483647))
; What the kernel computes, over the Vector API's rules.
(define-fun vo () (_ BitVec 8) (bvand (select VA k) (select VB k)))
(define-fun q () Int
  (wrap (+ (div (lwrap (* 274877907 (select A r))) 274877906944) (ite (< (select A r) 0) 1 0))))
(define-fun out () Int (ite (= ((_ extract 7 7) vo) #b1) (wrap (+ q (select B r))) 0))
; ensures: from the expression a / 1000 + b alone, for row r.
(define-fun valid ((V (Array Int (_ BitVec 8)))) Bool
  (= ((_ extract 7 7) (select V (div r 8))) #b1))
(assert (not (and
  (= (= ((_ extract 7 7) vo) #b1) (and (valid VA) (valid VB)))
  (=> (and (valid VA) (valid VB)) (= out (wrap (+ (jdiv1000 (select A r)) (select B r))))))))
(check-sat)                                 ; unsat: no input breaks the contract
```

## 5. What it changes in the record

Item 90 gains the boundary, the contract's shape and these results; of section 3's rules it records
only the first. The spike asked for two kernels at one width and two old bugs replanted. The
prototype did one of the two kernels, the nullable add. The division by a constant, whose lanes move
through `convertShape`, and both old bugs are still open; the sweep of section 4 is other evidence,
not a replacement. A real tool also needs its rules tested against the real API, the reference
evaluator in place of the hand-written reference, and the narrower widths. Nothing is started by
this note: the owner left the spike out of the aggregation milestone on 26 December 2026, and asked
for this trial the same day.

Tools: Z3 and cvc5, which Varka has. ByteBack and VerCors are read for their method only.
