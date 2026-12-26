# VARKA-684, part 4: the zone kernels proved from their bytecode

*Planned on 26 December 2026, by the owner's word of that day: "add the proofs to row 684 as extra
evidence, Opus builds it". Parts 1 to 3 are in `VARKA-684.md` and do not change. The method and the
prototype it was tried on are `m10/READING_CONTRACTS.md`; the wider plan is item 90 of
`m10/SCOPE.md`.*

## 1. What this part is

`zone_step.smt2` (part 2) proves the zone step's formula. The sweep (part 1) runs the kernels on
chosen instants. Nothing shows that the bytecode Varka emits computes that formula for every
instant. This part does: it reads the emitted class, follows it with unknowns in place of values, and asks Z3
and cvc5 whether the result can ever differ from the node's meaning.

**Extra evidence.** The proofs run nightly. Neither the row's "Done when" nor `m9/PLAN.md` 1.2 waits
for them, and the sweep and the planted faults stay as they are. A proof that no solver finishes is
recorded with its reason and holds up nothing else.

**What is trusted**: the JVM, the JIT, and the Vector API's documented behaviour (the owner, 26
December 2026). The rules this part writes for that behaviour are not trusted: section 3.3 tests
them. The fill and the zone data are Java checked by the sweep, and are outside the proof.

## 2. The claim

For `ToLocal(ts, zone)` in a form of `k` steps, over a batch of `n` rows:

    requires  each buffer holds n rows; outputs overlap neither an input nor each other;
              each null count agrees with its bitmap; longArgs holds base and k pairs (at, delta)
    ensures   for every row r < n:
                valid(out, r) == valid(ts, r)
                valid(ts, r)  => out[r] == ts[r] + base + sum over k of (ts[r] >= at ? delta : 0)
              and no byte or bit outside the n rows is written

The sums wrap as Java's do, so with the masked step no bound on `at`, `delta` or `ts` is needed.
Row 689's step with no mask needs one more `requires`, the span of `VARKA-684.md` 2.4, and its
kernels are added here when that row merges. A kernel that may decline has two clauses more: when
it must, and when it may.

## 3. The design

### 3.1 In Java, over the class file

Test code in catalyst's Varka test package, read with `java.lang.classfile`, as item 90 says. The
Python prototype parsed `javap`'s text; its rules are the starting point and its code is not
carried over. The output is an ordinary proof file in the form `dev/varka_prove.sh` reads, so the
pinned solvers, the time limits, the expected verdicts and the self-test are the ones Varka has.
The files are written under `target/` and not committed: they change with every emitted byte.

### 3.2 The classes

| name | what it does |
| :--- | :--- |
| `VarkaTerm` | a formula over bit-vectors and booleans: prints itself as SMT-LIB, and computes its own value for given inputs |
| `VarkaVectorRules` | one rule for each Vector API method, operator and `VarkaVectorSupport` helper: terms a lane in, terms a lane out |
| `VarkaKernelWalk` | runs `run`, `runDense`, `runMasked`, the loops and the epilogues of a class over terms, and collects the claims to prove |
| `VarkaTermReference` | the meaning of an IR tree, as terms |
| `VarkaKernelProofs` | the list of kernels, and the writer of the proof files |

A call with no rule stops the walk with the method's name. It is never skipped.

### 3.3 The rules are tested

Because a term can compute its own value, each rule is run against the real thing:

- `VarkaVectorRulesSuite` calls the real Vector API method, or the real helper, on boundary and
  seeded random lanes at 128, 256 and 512 bits, and compares every lane with the rule's value.
- It fails when `VarkaVectorRules` holds a rule that no test reads.
- `VarkaTermReference` is compared the same way with `VarkaReference`, which row 276 holds to
  Spark's interpreter.

A species wider than the machine's vectors still runs, on the Vector API's Java fallback, so every
width is tested on every runner.

### 3.4 What is new after the prototype

1. **`long` lanes**, and `longArgs` as unknowns.
2. **Narrow groups.** At 8 lanes a group fills one validity byte. At 4 and 2 lanes several groups
   share it, so the walk also proves that a store of validity bits keeps the other bits of its byte.
3. **The masked add** of the zone step.

`convertShape`, doubles and division stay with item 90. The kernels of `hour` and `second` need all
three, so they are not proved here.

### 3.5 Bits alone

Every kernel in the list adds, compares and selects, so bit-vectors are enough and the prototype's
untested translation to integers is not used. A kernel whose claims time out in bit-vectors leaves
the list, with its reason here.

## 4. The steps

Each is one pull request under 1000 counted lines, with a high review. None changes an emitted byte
or any main source. A build sheet with premises and commands is this file's first change in each.

### 4.1 Part 4a: the terms and the tested rules

Branch `varka-684d`; title `[VARKA-684] State the Vector API's rules and test them against the API`.
`VarkaTerm`, `VarkaVectorRules` and `VarkaVectorRulesSuite`, for the calls of the kernels of 4b at
three widths. It waits for nothing.

**Done when** every rule has a test at 128, 256 and 512 bits, and a rule broken on purpose (the
lane order of `fromLong`, a signed for an unsigned compare) fails its test.

### 4.2 Part 4b: the walk, on kernels that exist

Branch `varka-684e`; title `[VARKA-684] Prove emitted long and int kernels from their bytecode`.
`VarkaKernelWalk`, `VarkaTermReference`, `VarkaKernelProofs`, and a step in the `proofs` job of
`varka-fuzz.yml` that writes the files and runs them under both solvers. It waits for 4a.

The kernels, each at 128, 256 and 512 bits: `a + b` over `bigint`, `if(a > b, a, b)` over
`bigint`, the same two over `int`, and `date_add(d, 7)`.

**The planted faults.** A list of changed instructions, each in the class the emitter wrote, and
each of which a named claim must refuse: `and` for `or` in the validity word, `GT` for `GE`, a
group's offset one lane off, the epilogue's mask dropped, a store of validity that overwrites its
neighbours' bits, and the wrong literal index.

**Done when** the nightly job is green with every kernel proved by both solvers, or the ones proved
by one named here with the reason, and every planted fault is refused.

### 4.3 Part 4c: `ToLocal`

Branch `varka-684f`; title `[VARKA-684] Prove the zone kernels from their bytecode`. It waits for
4b, part 2, and rows 682 and 657, since no zone kernel can be emitted before them. It adds `ToLocal` in
the forms `ONE`, `STEPS_2` and `STEPS_8` at three widths, with a literal zone. The meaning is
written with the select of `VARKA-684.md` 4.6 (`SEL`), so the paper proof and this one state the
same step.

**The planted faults**: `GT` for `GE` in a step, a step's `delta` subtracted, two steps reading the
same pair, and `base` left out.

**Done when** the three forms are proved at three widths, or an unfinished one is named here with
its reason, and the four faults are refused.

## 5. Who builds it

Opus, by the owner's word of 26 December 2026, one part at a time.

## 6. Risks

1. **The walk is a second reading of the emitter's code, and can be wrong the same way.** The rules
   and the reference are tested against real code (3.3), and the planted faults show that a claim
   can fail.
2. **A solver runs out of time.** In the prototype 34 of 120 claims of `dayofweek` were proved by
   one solver only. The kernels here have no division; section 3.5 says what happens otherwise.
3. **An emitter change breaks the walk.** It stops at the unknown call by name. The proofs are
   nightly, so a red night asks for a rule and blocks no pull request.
4. **It takes time from the zone rows.** 4a and 4b wait for none of them, and 4c starts after them.

## 7. Predictions, registered before the build

1. 4a needs between 25 and 45 rules.
2. Every kernel of 4b is proved by both solvers, each in under two minutes on a runner.
3. `STEPS_8` is the slowest and is proved by at least one solver within the nightly limits.
4. The proofs find no wrong answer in a kernel that is on master.

## 8. Outcome

*To be written when the part closes.*
