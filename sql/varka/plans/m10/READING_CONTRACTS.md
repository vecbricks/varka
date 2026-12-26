# Reading for the verification items: contracts on the generated code

Read on 26 December 2026 at the owner's request, after `READING_RATTLE.md`: can the emitter write a
contract for each kernel it generates, and a checker prove the kernel's bytecode against it? Two
papers were read, and one loop step was tried by hand on the solvers Varka pins.

| paper | read |
| :--- | :--- |
| Paganoni and Furia, "Verifying Functional Correctness Properties At the Level of Java Bytecode", FM 2023, `arxiv.org/abs/2409.20071` | sections 3 to 6 |
| van den Haak and others, "HaliVer: Deductive Verification and Scheduling Languages Join Forces", `arxiv.org/abs/2401.10778` | sections 1 and 4, parts of 3 and 5 |

Every claim carries how it was checked: **[R]** read in the paper or its tool's README, **[V]** read
in Varka's record or sources, **[M]** measured for this note, **[I]** this note's inference.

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
* **Frames are coarse**: a method modifies nothing or the whole heap [R], where a kernel's contract
  must say which buffer it writes [I].
* **The tool's licence is GPL-3.0** [R], so its code cannot be copied into Varka; its method is
  published and can be followed [I].

## 2. HaliVer: contracts carried through a code generator

Halide generates optimised C from an algorithm and a schedule. HaliVer takes the contract from the
algorithm, carries it through the generator to the C code, adds the loop invariants and memory
permissions itself, and proves the C with VerCors [R]. This is the shape asked about here, and the
paper gives its reason for not proving the compiler: a large first cost, and more for each change
[R].

* Memory safety was proved for 21 of 23 programs with no hand-written annotation, and the function
  for 19 of 20, each within ten minutes [R]. By hand the annotations would be ten times as many [R].
* A contract transformed wrongly fails to verify, so an error there costs a proof and not
  soundness [R].
* **Vectorised code is not supported**, since VerCors cannot verify it; it is named as future work
  [R]. No reading so far found a tool that does this for vector kernels [I].
* **Some verdicts change from run to run**, and one failure is put down to quantifiers the solver
  instantiates too often [R].

## 3. What a kernel's contract would say

For a nullable `a + b` [I]:

```
requires  the inputs and the output hold n rows; the output overlaps no input
ensures   the kernel declined, or for every row i < n:
            valid(out, i) = valid(a, i) and valid(b, i)
            valid(out, i) implies out[i] = wrap(a[i] + b[i])
loop      rows [0, i) meet the ensures clause; i is a multiple of the group's rows
```

Three rules follow from the readings [I]:

1. **`ensures` comes from the reference semantics, never from the emitter.** Otherwise one fault
   writes the wrong code and the contract that excuses it. The loop fact may come from the emitter,
   because the checker proves it.
2. **No "for every row" reaches the solver.** The checker proves one group at a symbolic index, so
   the loop fact is needed only at that group's rows; that every row belongs to one group is proved
   once, for the loop's shape. This avoids HaliVer's unstable verdicts.
3. **Contracts are data beside the class, not calls inside it**, so a kernel's bytes, which
   `emitted_bytes.json` pins, do not change.

Varka's helpers, such as `VarkaVectorSupport`'s, get contracts of their own, proved once and assumed
at each call.

## 4. One loop step, tried by hand

Item 90 names the risk that decides it: multiplies prove over integers, null masks over bits, and
each encoding fails on the other's half. The trial states one step of the vector loop, eight `int`
lanes at a symbolic group, with values as integers that wrap, validity as bytes of bits, and the two
meeting only in booleans. It ran on the laptop under the pinned Z3 5.1.0 and cvc5 1.4.1 [M]:

| the step | verdict of both | Z3 | cvc5 |
| :--- | :--- | ---: | ---: |
| nullable `a + b` | proved | 25 ms | 29 ms |
| nullable `a / 1000 + b`, by multiply and shift | proved | 625 ms | 498 ms |

The times are the middle of three runs. Four faults were planted, and both solvers refuted each in
under half a second [M]: validity read a byte a lane, `or` for `and` in the output's validity, no
wrap on the sum, and the high lanes taken from the wrong half.

**What it does not show.** The step was written by hand from what a kernel does, not read from an
emitted class. It has no `MemorySegment` addressing, no epilogue, no calendar arithmetic and no
`DOUBLE`, and its division has a known multiplier. It says that the split of integers and bits can
work on the smallest real shape, and not that it holds for a kernel of several expressions [I].

This is the query for lane 7 of the second step; `unsat` means no input breaks the contract, and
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

Item 90 gains the boundary, the contract's shape and rule 2 above. Its spike stays as it is, two
emitted kernels and two old bugs replanted, with one addition: the emitter writes the loop fact and
the checker proves it. Nothing is started by this note; the owner left the spike out of the
aggregation milestone on 26 December 2026.

Tools: Z3 and cvc5, which Varka has. ByteBack and VerCors are read for their method only.
