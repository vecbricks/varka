# VARKA-789: read every lane of a per-lane call from its source vector

## 1. Where this came from

Row 789 of `m8/PLAN.md`, filed 13 December 2026 from the diagnosis of part 770b's haversine
runs (`m8/results/VARKA-789-chained-lane-calls.md`): the per-lane `Math` call reads lane k from
the vector it has just written lane k-1 into with `withLane`, so each call's argument waits on
the previous call's result and the calls of one vector run one after another. The laptop probe
read the chained form at 1.4 to 2.0 times a scalar loop and the independent form at 0.85 to 1.1.

## 2. The admission check, done

The emitted sequence today, from `dev/varka_emit.sh "tanh(x)" "atan2(x, y)" --columns
x:double,y:double --bytecode` before the change (8 lanes):

- one operand: per lane `dup; ldc k; lane; invokestatic Math.tanh; ldc k; dup_x2; pop; withLane`,
  the `dup` copying the vector the previous lane's `withLane` returned;
- two operands: per lane `dup2; ldc k; lane; dup2_x1; pop2; ldc k; lane; invokestatic;
  ldc k; dup_x2; pop; withLane`, both read from the accumulator `acc`.

The chain is therefore in the emitted code, not only in the JIT's output. The check would have
rejected the row had the lane reads come from a vector no `withLane` had touched already.

## 3. The design

### 3.1 The mechanism

A per-lane call keeps the source vector untouched and inserts each result into a separate
result vector (the same reference at the start, since vectors are immutable and the first
`withLane` makes a new one).

- One operand (`emitMathLaneCall`), stack `[v, r]`: per lane `dup2; pop; ldc k; lane; call;
  ldc k; dup_x2; pop; withLane`. The read is from `v`, the insert goes into `r`; no local.
- Two operands (`emitMathBinary`): both operands go to two scratch locals
  (`Slots.binaryTmp`), every lane reads `aload x; ldc k; lane; aload y; ldc k; lane`, and the
  result vector on the stack is the only one `withLane` replaces. A stack-only form would need
  the operands three deep, which no `dup` shuffle reaches.

No option switch: the bits are unchanged and the old form is the defect.

### 3.2 What is deliberately unchanged

`MathFinish` already reads its operands from locals and its vector is the accumulator the call
inserts into, so its calls are independent; its emission is untouched.

## 4. Files

| file | what |
|---|---|
| `VarkaVectorWalk.java` | `emitMathLaneCall`, `emitMathBinary` |
| `Slots.java` | `binaryTmp`, two locals per `MathBinary` |
| `VarkaPerLaneCallSuite.java` | the bytecode check |
| `emitted_bytes.json` | regenerated |

## 5. Tests, and what each is for

- `VarkaPerLaneCallSuite`: at 2, 4 and 8 lanes the instructions before each library call read
  the lane from the source (`dup2; pop` for one operand, two loads of fixed locals for two).
  Fails on the old form, where the read follows a `dup` of the accumulator.
- The existing math, emitter, coverage and fuzz suites hold the bits unchanged.

## 6. The measurement

Mechanism only on the laptop; the committed runs are row 789's own done-when.

## 7. Risks

1. A scratch local per `MathBinary` raises the local count; the emitted-bytes record and the
   budget suites show it.

## 8. Sequencing

Emitter and test in one commit, then the regenerated files.

## 9. Outcome

Measured on 15 December 2026 on master `d4ea0ffd732` (after #2182), world class, ns a row, from the
committed files named in row 789. `VarkaHaversineBenchmark`, stock Spark's projection against the
default kernel, every row bit for bit stock's: EPYC 7763 (run 49459922388) 90.0 against 61.9, before
the fix 90.1 against 105.9; EPYC 9V45 at 512 bits (49459926992) 57.8 against 37.2, before 59.1
against 85.8; at 256 bits (49459931218) 55.9 against 39.9, before 60.1 against 79.5. The row's
done-when, the kernel at least level with stock on the 7763 and the 9V45, is met. The per-lane rows of
`VarkaHyperbolicPortBenchmark` (runs 49459935481 and 49459940483) moved with it: `tanh` on
ordinary data 25.6 to 14.2 ns on the 7763 and 21.8 to 8.5 on the 9V45. The diagnosis predicted
parity with stock (`results/VARKA-789-chained-lane-calls.md`); the kernel is faster than stock.
