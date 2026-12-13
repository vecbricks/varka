# VARKA-779: fuse try_abs and try_negative

## 1. Where this came from

Row 779 of `m8/PLAN.md` (filed by the lead). The upstream sync of 26 November 2026 brought
SPARK-62149, `try_abs` and `try_negative`, and the census (`census.tsv`, rows `try_abs` and
`try_negative`, need `semantics`, row 663) lists them over byte, short, int, bigint, float,
double, dec, ym and dt with nothing fused for the integral and interval types.

## 2. The admission check, done

- Spark: `TryAbs` and `TryNegative` (`TryEval.scala`) are `RuntimeReplaceable`. An integral or
  ANSI-interval argument builds `AbsOrNull` or `NegateOrNull` (`arithmetic.scala`, over
  `UnaryArithmeticOrNull`); a calendar interval builds `NegateOrNull` too, and a string a
  `try_cast` to double. Every other type is plain `Abs` or `UnaryMinus` (float, double, decimal),
  which fuse today. The two nodes return NULL on the type's minimum value (byte, short, int,
  long, ym count, dt microseconds) and the `op` otherwise, in every evaluation mode, and are
  `nullable` always.
- Varka today: `VarkaNodeCompiler` matches `Abs` and `UnaryMinus` only; `AbsOrNull` and
  `NegateOrNull` have no arm, so every integral and interval `try_abs`, `try_negative`
  declines. The IR's `IntNeg` has `Overflow.WRAP` and `FAIL` only: `Analysis` and the walk
  refuse `Overflow.NULL` there ("Spark has no try_negative").
- Precedent: `try_add` and the TRY casts. The IR already nulls a lane by value with
  `GuardedRange(child, lo, hi, Overflow.NULL)` (a node owning its validity word, setting
  `nullsFromValidInputs`), used by `yearsToMonths` and the rounding family. The only input
  `IntNeg` overflows on is the lane's minimum, so
  `try_negative(x) = IntNeg(WRAP, GuardedRange(x, MIN + 1, MAX, NULL))` and `try_abs(x)` is the
  same with the `abs` flag. No new node, so no new reference arm, SMT node or cost-table row.
  The guard comes off where the range lattice rules the minimum out (`cannotOverflow`), as the
  FAIL forms' check does.
- What the check would have rejected: adding `NULL` to `IntNeg` (a new mode through the IR,
  reference, SMT and cost table, for one compare fewer than the two a guard costs).
- A guard on the long lane (bigint, dt) declines on a two-lane host, as every checked 64-bit form
  does (`DeclineSink.declinesTwoLaneChecks`).

## 3. The design

### 3.1 The lowering

`VarkaNodeCompiler` gets arms `AbsOrNull` and `NegateOrNull` per lane (int, long, narrow) and
`VarkaIntervalCompiler` the ym and dt ones. Each builds the operand as the matching `Abs` or
`UnaryMinus` arm does, passes it to `VarkaNodeCompiler.tryNegation`, which guards it and
puts a `WRAP` `IntNeg` over it. The result
is nullable whatever the operand. `try_negative` also builds `NegateOrNull` over a calendar
interval, outside the census's types: left declined. A string argument is `Abs(Cast(..., TRY))`, which needs no claim. `dec` is fused in
part (`dec^`) as `abs` and `negative` are; row 777 takes it up.

### 3.2 What is deliberately unchanged

`abs` and `negative` over decimals (the 128-bit band, `dec^`), the float and double forms, which
are already `Abs` and `UnaryMinus`, and `IntNeg`'s own modes.

### 3.3 Registered op counts

None pinned: the guard is the existing `GuardedRange/NULL` node.

## 4. Files

| file | what |
|---|---|
| `VarkaNodeCompiler.java`, `VarkaIntervalCompiler.java` | the arms and the guard helper |
| `VarkaCoverageSuite.scala` | rows per type |
| `VarkaExpressionCompilerSuite.scala`, `VarkaDifferentialHarnessSuite.java` | tests |
| `census_curated.txt`, generated files | the claims |

## 5. Tests, and what each is for

Each type: the minimum (null), the maximum, zero, a null input and a negative value, under
LEGACY and ANSI (try_ never raises), against Spark's row engine; at every lane width.

## 6. The measurement

None: a coverage port, not a performance claim.

### 6.1 Predictions, registered before the run

1. Both entries fuse for the eight non-decimal types, 16 pairs, and `dec` stays in part.

## 7. Risks

1. A narrow `GuardedRange` NULL at the byte or short lane may lack an emitter arm; the emitter
   suite would show it, and the fix would be to guard at the widened lane.
2. A kernel with a NULL guard refuses a dense body; the dispatcher falls back to the masked body.

## 8. Sequencing

Plan; compiler arms and tests; coverage rows and census claims; regenerated files.

## 9. Outcome

Built as planned: `AbsOrNull` and `NegateOrNull` over byte, short, int, bigint, ym and dt lower to
`IntNeg(WRAP, GuardedRange(x, MIN + 1, MAX, NULL))` (with the `abs` flag for `try_abs`), and float
and double go through plain `Abs` and `UnaryMinus`. Both entries are fused for the eight
non-decimal types (16 pairs, 617 to 633 fused entry-type pairs in the census); `dec` stays fused
in part (`dec^`), row 777's. The narrow-lane guard emitted without a new arm, so risk 1 did not
occur. Bigint and day-time forms decline on a two-lane host, as every checked 64-bit form does.

Tests: a compiler-suite test of the IR for every lane and of the two-lane decline, and a case in
`VarkaDifferentialHarnessSuite` holding both functions to the row engine over each type's
minimum, the value beside it, minus one, zero, one, the maximum and a NULL, in both ANSI modes;
the coverage rows run the same through the coverage harness. Left for later: a price for
`GuardedRange/NULL/<lane>` in the emit cost table (the planner sizes those groups by weights), and
no emitter-suite case of its own, since the harness and the coverage rows reach the same emission.
