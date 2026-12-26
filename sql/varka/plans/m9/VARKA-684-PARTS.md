# VARKA-684, part 4: the zone kernels proved from their bytecode

*Planned on 26 December 2026, by the owner's word of that day: "add the proofs to row 684 as extra
evidence, Opus builds it". Parts 1 to 3 are in `VARKA-684.md` and do not change. The method and the
prototype it was tried on are `m10/READING_CONTRACTS.md`; the wider plan is item 90 of
`m10/SCOPE.md`.*

## 1. What this part is

`zone_step.smt2` (part 2) proves the zone step's formula. The sweep (part 1) runs the kernels on
chosen instants. Nothing shows that the bytecode Varka emits computes that formula for every
instant. This part does: it reads the emitted class, follows it with unknowns in place of values,
and asks Z3 and cvc5 whether the result can ever differ from the node's meaning.

**Extra evidence.** The proofs run nightly. Neither the row's "Done when" nor `m9/PLAN.md` 1.2 waits
for them, and the sweep and the planted faults stay as they are. A proof that no solver finishes is
recorded with its reason and holds up nothing else.

**What is trusted**: the JVM, the JIT, and the Vector API's documented behaviour (the owner, 26
December 2026). The rules this part writes for that behaviour are not trusted: section 3.4 tests
them. The fill and the zone data are Java checked by the sweep, and are outside the proof.

## 2. The claim

For `ToLocal(ts, zone)` in a form of `k` steps, over a batch of `n` rows:

    requires  each buffer holds n rows, and n is at most 2^31 - 1 less one group;
              outputs overlap neither an input nor each other;
              each null count agrees with its bitmap;
              longArgs holds base and the k pairs (at, delta), from index numLiterals on
    ensures   the kernel returns 0, and for every row r < n:
                valid(out, r) == valid(ts, r)
                valid(ts, r)  => out[r] == ts[r] + base + sum over k of (ts[r] >= at ? delta : 0)
              every read is inside its buffer, and no byte outside the n rows' data and the
              bitmap's ceil(n / 8) bytes is written; bits past n in the last byte are zero or kept

The sums wrap as Java's do, so with the select or the masked add no bound on `at`, `delta` or `ts`
is needed. Row 689's step with no mask needs one more `requires`, the span of `VARKA-684.md` 2.4,
and its kernels are added here when that row merges. A kernel that may decline has two clauses
more, in place of "returns 0": when it must decline, and when it may.

The claim holds for each output of a kernel, and on each path the drivers take: the dense body, the
masked body, and the shortcut for a batch whose columns are all null.

## 3. The design

### 3.1 In Java, over the class file

Test code in catalyst's Varka test package, read with `java.lang.classfile`, as item 90 says. The
Python prototype parsed `javap`'s text. It is not in the repository; the lead gives the builder its
path. Its rules are the starting point and its code is not carried over.

The output is an ordinary proof file, run by `dev/varka_prove.sh` with its pinned solvers, expected
verdicts and self-test. A file outside `sql/varka/proofs/` runs as it is (tried on 26 December 2026
under both solvers). It opens with `(set-logic ALL)`, because the script inserts `java.smt2`, whose
integers a bit-vector logic refuses. The files are written under `target/` and not committed: they
change with every emitted byte.

### 3.2 The classes

| name | what it does |
| :--- | :--- |
| `VarkaTerm` | a formula over bit-vectors and booleans: prints itself as SMT-LIB, and computes its own value for given inputs |
| `VarkaVectorRules` | one rule for each Vector API method and operator, and for each `VarkaVectorSupport` helper (3.4) |
| `VarkaKernelWalk` | follows a class's methods over terms and collects the claims to prove (3.5) |
| `VarkaTermReference` | the meaning of an IR tree, as terms |
| `VarkaKernelProofs` | the list of kernels, and the writer of the proof files |

A call with no rule stops the walk with the method's name. It is never skipped.

### 3.3 Memory

Data is one term a lane, for the group's own rows. A load or a store raises two claims: its address
is the group's first row, and its last byte is inside the buffer. A bitmap is a term for the bytes a
group touches and one for the bits of those bytes before the call.

At 8 lanes a group fills one validity byte. At 4 and 2 lanes several groups share it, so a store of
validity raises a third claim: the other groups' bits of the byte are as they were. The epilogue's
store may zero the bits past `n` in the last byte, as `VarkaVectorSupport` does.

### 3.4 The rules, and their tests

- **A Vector API rule** takes terms a lane and gives terms a lane. `VarkaVectorRulesSuite` runs the
  real method and the rule's own value on boundary and seeded random lanes at 128, 256 and 512 bits,
  and compares every lane.
- **A helper that reads or writes validity a group at a time** is a rule over the bytes of 3.3. The
  suite runs the real helper on a buffer with random bytes around the group and compares all of
  them.
- **A helper for the whole batch** (`prepareOutputValidity`, `everyOutputReadsAnAllNullColumn`) is a
  rule over one row at any index: what the row's bit is after the call, for each plan string and
  each null count of zero, some and all. The suite compares it with the real helper's whole bitmap.
- The suite fails when `VarkaVectorRules` holds a rule that no test reads.

A species wider than the machine's vectors still runs, on the Vector API's Java fallback, so every
width is tested on every runner.

**The reference** is tested against `VarkaReference`, which row 276 holds to Spark's interpreter, on
seeded rows. That evaluator reads a zone and not a batch's arguments, so `ToLocal`'s term is tested
another way: its value, with the arguments the production zone data writes, against `java.time` on
the sweep's instants.

### 3.5 Loops

The walk cuts each loop at its head and proves one group at any row `i`, given that `i` is a
multiple of the lanes and below the loop's bound. Three claims make that enough: the loop starts at
row 0, a step adds one group, and the epilogue starts where the loop ends.

What a loop carries besides `i` is unknown at the head: a mask of rows to decline, or the least and
greatest value `date_add` keeps and compares after the loop. The fact about it is what the code
after the loop would answer: "declines" for the carried value on entry is false, and after a step it
is true exactly when it was, or when a row of the group asks for it. The prototype derived this from
the exit code with no annotation, for both shapes.

### 3.6 Bits alone, and a claim one solver leaves

Every kernel in the list adds, compares and selects, so bit-vectors are enough, and the prototype's
untested translation to integers is not used. A run sets `VARKA_PROVE_LIMIT_MS` to 30000 and
`VARKA_PROVE_RUN_LIMIT` to 600, the limits of the slow files.

Both solvers must prove a kernel's file. Where one cannot, the claims it leaves are written to a
second file, which a table in the test resources names with its solver and reason, and the script
runs that file under the one solver. A kernel with a claim neither proves leaves the list, with its
reason in section 8.

`convertShape`, doubles and division stay with item 90. The kernels of `hour` and `second` need all
three, so they are not proved here.

## 4. The steps

Each is one pull request under 1000 counted lines, with a high review. None changes an emitted byte
or any main source. Each step's builder first writes its build sheet, with premises and commands,
into this section.

### 4.1 Part 4a: the terms and the tested rules

Branch `varka-684d`; title `[VARKA-684] State the Vector API's rules and test them against the API`.
`VarkaTerm`, `VarkaVectorRules` and `VarkaVectorRulesSuite`, for every call the kernels of 4b make
at three widths. It waits for nothing.

**Done when** every rule is tested at 128, 256 and 512 bits, and three rules broken on purpose fail
their tests: the lane order of `fromLong`, `GE` for `GT` in a compare, and a group's validity store
that overwrites its neighbours' bits.

### 4.2 Part 4b: the walk, on kernels that exist

Branch `varka-684e`; title `[VARKA-684] Prove emitted long and int kernels from their bytecode`.
`VarkaKernelWalk`, `VarkaTermReference`, `VarkaKernelProofs`, and a suite that walks every kernel of
the list and proves none, so that the Build catches a call with no rule. It waits for 4a.

The kernels, each at 128, 256 and 512 bits: `a + b` and `if(a > b, a, b)` over `bigint` and over
`int`, and `date_add(d, 7)`.

**Done when** each file holds under both solvers in a run by hand, or under the exception of 3.6.

### 4.3 Part 4c: the planted faults and the nightly job

Branch `varka-684f`; title `[VARKA-684] Run the bytecode proofs nightly and plant faults in them`.
It waits for 4b.

The faults change one instruction of an emitted class, and a claim named beside each must refuse it:

| fault | kernel |
| :--- | :--- |
| `or` for `and` in the output's validity word | `if(a > b, a, b)` |
| a store of validity that writes the whole byte, at 4 and 2 lanes | `if(a > b, a, b)` |
| `LT` for `GT` in the condition | `if(a > b, a, b)` |
| `or` for `and` in the overflow test | `a + b` |
| a store's offset one lane off | `a + b` |
| the epilogue's mask dropped | `a + b` |
| `LE` for `LT` at the range's low end | `date_add(d, 7)` |

`GE` for `GT` in `if(a > b, a, b)` is not a fault: equal values give the same answer. It is the
control, which the proof must accept.

The nightly job is a new one in `varka-fuzz.yml`, shaped like `fuzz`: it compiles catalyst's tests,
writes the files, and runs them under both solvers. The `proofs` job has no JDK and stays as it is.

**Done when** the job is green on a dispatch in under 90 minutes, and every fault is refused.

### 4.4 Part 4d: `ToLocal`

Branch `varka-684g`; title `[VARKA-684] Prove the zone kernels from their bytecode`. It waits for
4c, for row 682, which emits the kernels, and for part 2, whose `SEL` (`VARKA-684.md` 4.6) states
the step. It adds `ToLocal` in the forms `ONE`, `STEPS_2` and `STEPS_8` at three widths, and the
rules and rule tests for the calls it brings: the step is a masked add or a blend, whichever row 682
keeps.

**The planted faults**, in `STEPS_2`: `GT` for `GE` in a step, a step's `delta` subtracted, and two
steps reading the same pair; in `ONE`, `base` left out.

**Done when** the three forms are proved at three widths, or an unfinished one is named in section 8
with its reason, and the four faults are refused.

## 5. Who builds it

Opus, by the owner's word of 26 December 2026, one part at a time.

## 6. Risks

1. **The walk is a second reading of the emitter's code, and can be wrong the same way.** The rules
   and the reference are tested against real code (3.4), and the planted faults show that a claim
   can fail.
2. **A solver runs out of time.** In the prototype 34 of 120 claims of `dayofweek` were proved by
   one solver only. The kernels here have no division; section 3.6 says what happens otherwise.
3. **An emitter change breaks the walk.** It stops at the unknown call by name. The proofs are
   nightly, so a red night asks for a rule and blocks no pull request.
4. **It takes time from the zone rows.** 4a to 4c wait for none of them, and 4d starts after row
   682.

## 7. Predictions, registered before the build

1. 4a needs between 25 and 45 rules.
2. Every kernel of 4b is proved by both solvers, and the nightly job takes under 90 minutes.
3. `STEPS_8` is the slowest and is proved by at least one solver within the nightly limits.
4. The proofs find no wrong answer in a kernel that is on master.

## 8. Outcome

*To be written when the part closes.*
