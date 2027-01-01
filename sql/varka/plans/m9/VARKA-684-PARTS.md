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
              longArgs holds base and the k pairs (at, delta), from index numLiterals on;
              the instants at of the k pairs rise (added by step 4d, which shows the need)
    ensures   the kernel returns 0, and for every row r < n:
                valid(out, r) == valid(ts, r)
                valid(ts, r)  => out[r] == ts[r] + base + sum over k of (ts[r] >= at ? delta : 0)
              every read is inside its buffer, and no byte outside the n rows' data and the
              bitmap's ceil(n / 8) bytes is written; bits past n in the last byte are zero or kept

The sums wrap as Java's do, so with the select or the masked add no bound on the size of `at`,
`delta` or `ts` is needed, and the select needs the order of the `at` alone. Row 689's step with no mask needs one more `requires`, the span of `VARKA-684.md` 2.4,
and its kernels are added here when that row merges. A kernel that may decline has two clauses
more, in place of "returns 0": when it must decline, and when it may.

The claim holds for each output of a kernel, and on each path the drivers take: the dense body, the
masked body, and the shortcut for a batch whose columns are all null.

*Correction, 26 December 2026, from step 4a.* The bound on `n` is too weak at 2 and 4 lanes. A
kernel computes a bitmap's size as `(n + 7) / 8` in `int`, which wraps for `n` above 2^31 - 8, so
`requires` also says that `n` is at most 2^31 - 8.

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

**Build sheet, 26 December 2026.** All of it is test code in catalyst's Varka package. It passes the
cap of 1000 lines, so it is three pull requests. Each is on the one before, so the next opens when
the last has merged:

| step | branch and title | files | lines |
| :--- | :--- | :--- | ---: |
| 4a1 | `varka-684d1`, `[VARKA-684] Add bit-vector terms that print as SMT-LIB and compute their value` | `VarkaTerm`, `VarkaTermSuite`, this sheet | 730 |
| 4a2 | `varka-684d2`, `[VARKA-684] State the Vector API's rules and test them against the API` | `VarkaVectorRules`, `VarkaVectorRulesSuite` | 840 |
| 4a3 | `varka-684d`, `[VARKA-684] State the validity helpers' rules and test them on real bitmaps` | the same two files | 640 |

*The premise, the list of rules.* The five kernels of 4b were emitted at the three widths by
`VarkaEmitDump --class-file` in a JVM with `-XX:MaxVectorSize=16`, `32` and `64`. The laptop has
AVX-512, so 512 bits is its own width. For the two `if` kernels `--options lanesOverride=<lanes>` was
also tried at 128 and 256 bits, and writes the same bytes, so 4b can emit every width in one JVM. The
emitter was the one built in the worktree of `varka-654b-ltz` (`8a6e7812e29`), whose engine
module and `codegen/varka` package differ from this branch's base in `LongRangeOps` and
`VarkaChronoZoneChanges` alone. The fifteen classes make these calls, and each is one rule:

| owner | calls | made by |
| :--- | :--- | :--- |
| `IntVector`, `LongVector` | both `fromMemorySegment` and both `intoMemorySegment`, with a mask and without | every kernel |
| | `add` | `a + b`, `date_add` |
| | `lanewise` with `AND` and `XOR`, `compare(LT, scalar)` | `a + b` |
| | `compare(GT, Vector)`, `blend` | `if` |
| | `broadcast`, `min`, `max`, `compare(LT, scalar)`, `compare(GT, scalar)` | `date_add` |
| `VectorMask` | `fromLong` | every kernel |
| | `and`, `or`, `anyTrue` | `a + b`, `date_add` |
| | `toLong` | `if` |
| `VectorSpecies` | `loopBound(int)`, `indexInRange(int, int)` | every kernel |
| `VarkaVectorSupport` | `ofAddress`, `prepareOutputValidity` | every kernel |
| | `everyOutputReadsAnAllNullColumn` | `a + b`, `date_add` |
| | `validityBitsAt2`, `4`, `8`, `16` by the lanes, `partialValidityBitsAt` | `a + b`, `if` |
| | `orValidityBitsAt2`, `4`, `8`, `16` by the lanes, `orPartialValidityBitsAt` | `if` |

That is 34 rules: 21 of the Vector API, one for the int and the long vector together, and 13 of
Varka's own.

*What else the walk of 4b meets in these classes*, none of it a rule:

- the operators `iadd`, `isub`, `ior`, `lmul`, `ldiv`, `land`, `lor`, `lxor` and `i2l`. `VarkaTerm`
  has them all. The `ldiv` is by the constant 8, in `(n + 7) / 8`;
- the fields `VarkaMaskGuard.ones`, which `VarkaMaskOfWordSuite` holds to be -1, and
  `VarkaMaskGuard.OPEN`, which is 0 or -1 by the host and so an unknown;
- the plans `f` for the dense body, and `&` of two columns, `c` and `z` for the masked one. The rule
  has the two other steps, `Z` and `|`, as well.

4c's faults bring three operators more, each one line: `lanewise` with `OR`, and `compare` with `LE`
and `GE`.

*Two choices.* `VarkaTerm` is not `VarkaSmtTerm`, whose longs are integers: that one has no `&` or
`|` of two unknowns, and prints a shared operand once for each use. And a rule says when it may be
used, in two lists that 4b proves at each use:

- what it `requires`, such as a load being inside its segment. The call throws exactly when one is
  broken, and the suite holds the rule to that;
- what its caller `promises`, which the call does not check. `prepareOutputValidity` works on
  addresses, so its promises are section 2's: the outputs overlap neither a column's bitmap nor each
  other, each bitmap holds its bytes, a column with some nulls among them, and `n` is from 0 to
  2^31 - 8. The rule takes each bitmap's address and size as operands for this. `indexInRange`
  promises an offset of 0 or more, because the source of JDK 25's first release computes
  `limit - offset` as an `int`, which wraps for a negative offset and a large limit. 25.0.5 does not.

The suite fails when a test does not evaluate a requirement or a promise of its rule, and when no
round breaks one.

*Commands.* Both suites, in CI or by hand:

    build/sbt 'catalyst/testOnly *VarkaTermSuite *VarkaVectorRulesSuite'

They write `terms.smt2` and `rules.smt2`, which hold what each term prints to the value it computed:

    VARKA_PROVE_LIMIT_MS=30000 dev/varka_prove.sh --solver both \
      target/varka-kernel-proofs/terms.smt2 \
      target/varka-kernel-proofs/rules.smt2

The limit is for the check of `*` at 64 bits, which takes Z3 about 4 seconds on an idle laptop. A
rule named for a width, such as `validityBitsAt4`, is tested at the species of that many lanes; every
other rule is tested at all three widths, for int and long lanes.

*What it showed, 26 December 2026, on the laptop under JDK 25.0.5.* The 34 rules, inside prediction
1's 25 to 45, agree with the real calls with the host's AVX-512 and under `-XX:UseAVX=2` and
`-XX:UseAVX=1`. Both solvers hold the 364 checks of the two files. The three planted rules fail their
tests, which the suite asserts. By hand, 39 more changes were made to the rules, one at a time: the
suite refused 38, and the other, which operand `min` gives for equal lanes, changes no answer. The
two suites take about 5 seconds together.

### 4.2 Part 4b: the walk, on kernels that exist

Branch `varka-684e`; title `[VARKA-684] Prove emitted long and int kernels from their bytecode`.
`VarkaKernelWalk`, `VarkaTermReference`, `VarkaKernelProofs`, and a suite that walks every kernel of
the list and proves none, so that the Build catches a call with no rule. It waits for 4a.

The kernels, each at 128, 256 and 512 bits: `a + b` and `if(a > b, a, b)` over `bigint` and over
`int`, and `date_add(d, 7)`.

**Done when** each file holds under both solvers in a run by hand, or under the exception of 3.6.

**Build sheet, 26 December 2026.** Test code again, and past the cap of 1000 lines, so three pull
requests, each on the one before:

| step | branch and title | files |
| :--- | :--- | :--- |
| 4b1 | `varka-684e1`, `[VARKA-684] State a kernel's contract and its trees' meaning as terms` | `VarkaKernelBatch`, `VarkaTermReference`, `VarkaKernelProofs` (the list), `VarkaTermReferenceSuite`, this sheet |
| 4b2 | `varka-684e`, `[VARKA-684] Follow an emitted kernel's bytecode into claims` | `VarkaKernelWalk` |
| 4b3 | `varka-684e3`, the title above | the proof files in `VarkaKernelProofs`, `VarkaKernelProofsSuite`, the results below |

*Premises.* The kernels are built from IR and not from SQL, under `VarkaEmitOptions.DEFAULTS`, so no
config and no cell of the option matrix decides what is proved. The fifteen classes were compared
with the ones `VarkaEmitDump` writes for the SQL, each in a JVM of its own width: the bytecode is
the same. One JVM emits all three widths by `lanesOverride`, and wrote the same fifteen files under
AVX-512, under `-XX:UseAVX=2 -XX:MaxVectorSize=32` and under `-XX:MaxVectorSize=16`. The emitter was
again the one built in the worktree of `varka-654b-ltz`.

*What is claimed at each use*: every requirement and promise of a rule, and every fact the walk
takes as given of the counter at the loop's head, of the first row and again of the next.

*What is taken as given and proved by no solver.* A review found the loop's step missing here, so
this is the whole list:

- The contract, `VarkaKernelBatch`. As terms: the bounds of `n` and of the null counts, the bitmaps'
  addresses, that an output's bitmap overlaps no other bitmap, and, since step 4d, that the changes
  in a zone node's arguments rise. In words only: an output's values
  overlap no other buffer and its bitmap no buffer of values, a null count agrees with its bitmap, a
  buffer holds the batch's rows and lives as long as the call, and each array is there with an entry
  for every column, output and literal. A test holds the terms to a few real batches.
- The meaning, `VarkaTermReference`: held by a test to `VarkaReference`, and its declines to
  `Math.addExact` and the guard's bounds, on seeded rows.
- What a rule of 4a gives. The rules are tested on the machine's own Vector API and not proved.
- `VarkaMaskGuard.ones` is -1, which `VarkaMaskOfWordSuite` holds. `OPEN` is any long.
- The walk's own reading of the JVM's instructions, and that the class verifies. A number of another
  width than its opcode, array or call names is refused.
- The argument that joins the claims, which is in words: one turn at any row stands for all turns;
  `loop` and then `epilogue`, known by their names, cover the rows below `n & -lanes` and the rest;
  and a store changes no memory but the group's window, which is all its rule speaks of.
- That the kernels' trees and options are the ones the compiler uses for the SQL, compared by hand.
- The solvers, two that agree, and `Script`, which prints the terms for them.

Not claimed at all: which nonzero number a decline returns, and the value stored under a null. The
walk refuses what its cut would lose: a value on the stack, or a store, that crosses the loop's head
or its way out, a loop inside an epilogue, a jump into a loop, and an exception handler.

*How the walk goes.*

- It takes every path by itself, so a kernel of two columns has nine paths or more in each masked
  body, by the columns' null counts. A branch on a constant is followed and not forked.
- A group's bitmap bytes are unknown before it, but for its own rows' bits: those are what
  `prepareOutputValidity` left. This is true at the loop's first group, and stays true because each
  group is claimed to keep the bits of the others in its byte (3.3).
- The decline fact of 3.5 is the code after the loop, followed from the locals at the loop's head.
- The epilogue is the same group step at row `n & -lanes`, where only the rows below `n` are to be
  right and the others are to be left alone.
- A segment is claimed to be no longer than its buffer, since a load's own bound is relative to the
  size the kernel gave.
- Each path is also a check that expects `sat`: some batch takes it, up to its first use of a buffer.
  After that a path can be impossible for a good reason: with a column of nulls alone no row can
  overflow.

`VarkaKernelWalk` refuses what the fifteen classes do not have, by name: another instruction, a
second loop, a body in several groups. 4c brings the rules for `OR`, `LE`, `GE` and a compare by
`LT` with a vector: without that one its fault of `LT` for `GT` stops the walk and is not refused by
a claim.

*Commands.* `build/sbt 'catalyst/testOnly *VarkaTermReferenceSuite *VarkaKernelProofsSuite'` writes
the files, and

    VARKA_PROVE_LIMIT_MS=30000 VARKA_PROVE_RUN_LIMIT=600 xargs dev/varka_prove.sh --solver both \
      < target/varka-kernel-proofs/kernels.txt

proves them. The suite deletes the old files before it walks and writes that list last, so a kernel
that is renamed, dropped or refused leaves no file to prove in its place.

*What it showed, 26 December 2026, on the laptop.* Both solvers prove all fifteen files, 22411
checks in all, run eight at a time:

| kernel | Z3 at 128, 256, 512 bits, seconds | cvc5, seconds |
| :--- | ---: | ---: |
| `a + b`, `bigint` | 16, 20, 61 | 20, 36, 96 |
| `a + b`, `int` | 24, 32, 111 | 37, 84, 253 |
| `if(a > b, a, b)`, `bigint` | 5, 8, 18 | 16, 32, 77 |
| `if(a > b, a, b)`, `int` | 13, 13, 45 | 29, 66, 203 |
| `date_add(d, 7)` | 6, 4, 18 | 3, 6, 23 |

No exception of 3.6 was needed, and no kernel has a wrong answer. Z3 left some claims about all of 8
or 16 lanes undecided at 30 seconds, so a load's bounds, a row's null bit and its value are now a
claim a lane. The slowest file takes cvc5 253 of its 600 seconds, which 4c has to watch on a slower
runner.

Faults were tried by hand at 128 bits on `a + b` and `if` over `bigint` and on `date_add`: one
instruction or constant changed at a time, 496 changes under Z3. The walk stopped at 61 and the
solver refused 352. The 83 it accepted were classified by what reads the changed value: none changes
a row or whether the batch declines. They are values no path reads, a flag of 2 for 1, a range check
that starts one day inside the range, a shortcut taken less often, and the number of a nonzero
status. That number is outside the claims, which ask only that a status is not zero: it names the
reason in the metrics. The group store that overwrites its byte is refused by "keeps the other
groups' validity", at 2 and at 4 lanes.

Three more faults were planted for what the review and the reading after it found, and both solvers
refuse them. Two held under the walk before: a loop with masked loads and stores that runs to `n`,
now refused by "the next row is not past the whole groups", and a `bigint` kernel that reads its
literal from the int array, refused by its values. The third, a loop whose head resets what its
range check kept, broke another claim before, and now "the loop answers what its head asks" too. In
the test of the reference, a guard's low bound left out of `mustDecline` and a `mayDecline` that is
always true both fail.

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

**Build sheet, 29 and 30 December 2026.** One pull request, on the branch
`varka-684f-planted-faults`:

| file | what |
| :--- | :--- |
| `VarkaKernelFaults`, new | the faults of the table, where each goes, and the files that hold them |
| `VarkaKernelProofsSuite` | writes those files beside the kernels' own |
| `VarkaVectorRules` and its suite | the rules for `OR`, `LE`, `GE` and a compare by `LT` with a vector, 38 rules in all |
| `varka-fuzz.yml` | the job `bytecode-proofs`, and its place among the jobs whose failure is reported |

*How a fault is held to be refused.* A file that fails does not say why: a solver out of time fails
it too. So `faults_<kernel>.smt2` asks for the opposite: does some batch take a path of the changed
method and break the named claim there? It expects `sat`. The same claims of the class as emitted
are proved in the kernel's own file. The control, `control_<kernel>.smt2`, is a whole file of the
kernel with `GE` for `GT`, for `bigint` and `int` at 128 bits, and has to hold as any other.

*Where the faults go.* Into every kernel of the table's expression, at each width, and into each
method that has the place: both loops and both epilogues, or the masked ones alone for the validity
word. All of a kernel's methods are changed at once and each is asked about by itself. That is the
same as a class for each, since a claim about one method reads nothing of another's body. The suite
fails when a fault finds more or fewer places than it names, when the class does not change or does
not verify, and when the walk makes no claim of the name. A kernel added to the list with no fault
stops it too, so 4d has to bring its own.

*The claims, and three faults that differ from the table's words.*

| fault | claim that refuses it |
| :--- | :--- |
| `or` for `and` in the validity word | the output is valid when lane 0's row is |
| a store of validity to the whole byte | the other groups' validity is kept |
| `LT` for `GT` | the output has the right value in lane 0 |
| `or` for `and` in the overflow test, `LE` for `LT` | only a row that may decline is asked for |
| a store one lane off | the store is at the group's first row |
| the epilogue's mask dropped | the output is not written past the batch |

- The store to the whole byte is the call of `orValidityBitsAt8` where `orValidityBitsAt2` or `4`
  stood. It ORs a byte and does not overwrite it, but it is one instruction with a tested rule, and
  it sets bits of the other groups' rows. It has a place in the masked loop alone.
- The mask is not taken out but opened: `indexInRange` is given 2^31 - 1 for the batch's end, so
  every lane is in it, and the call and its rule stay.
- The store one lane off takes two instructions more, which add a lane's bytes to its offset.

*What the solvers answered on the laptop.* No Java ran for this step, so nobody has yet compiled
it, planted a fault through it or proved a file it wrote. What was run is the text of 4b's fifteen
files, changed by a script as each fault changes the terms. Every fault was refused by its claim in
every method, at each width and lane type it has, by both solvers. The same claims of four of 4b's
own mutants, written by the real walk at 128 bits over `bigint`, were refused as well: the `or` in
the validity word of the loop and of the epilogue, and the open mask in both epilogues. The claims
unchanged hold at 128 bits, and so do the two controls. A file of faults takes a solver under a
second. The largest file, `a + b` over `int` at 512 bits, took cvc5 about 130 seconds on an idle
laptop, against 253 beside seven others.

*The job.* It runs the four suites through sbt, then a run for each file and solver, one a core,
the 32 files of the kernels and also `terms.smt2` and `rules.smt2`. A file has 1800 seconds and not
the 600 of 3.6, since four runs share a runner's cores; a check keeps its 30. A run counts only when
its log says that it holds.

*What GitHub answered, 31 December 2026.* The nightly run 52934338688, on master at 082073d32c4, ran
the job in 14 minutes 36 seconds on an EPYC 7763. Both solvers hold every file: the fifteen kernels,
their faults, the two controls, `terms.smt2` and `rules.smt2`. The slowest is `a + b` over `int` at
512 bits, 267 s under cvc5 and 140 s under Z3. So the "Done when" of this step is met.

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

**Build sheet, 1 January 2027.** One pull request, on the branch `varka-684g-zone-bytecode`, test
code alone:

| file | what |
| :--- | :--- |
| `VarkaKernelProofs` | nine kernels: `CAST(ts AS TIMESTAMP_NTZ)` in three forms at three widths. A kernel now has options, and these name the form, the blend and the mask, so no change of a default changes what is proved |
| `VarkaTermReference` and its suite | what `ToLocal` means: the instant, plus the first offset, plus the difference of every change it has reached. The suite holds it to `java.time`, with the arguments that production writes, around every change of four zones from 1970 to 2038 |
| `VarkaKernelBatch` | the batch's arguments after the literals, and a new fact of the contract |
| `VarkaKernelWalk` | a claim for each case of a row's value |
| `VarkaVectorRules` and its suite | `add` of a scalar, `compare` with a scalar by `GE`, `blend` of a scalar: 41 rules |
| `VarkaKernelFaults` | the four faults, one for `STEPS_8`, and a fault of two instructions |

*The claim of section 2 was false for a blend.* Row 682 kept `BLEND`: a step puts in the sum of all
differences so far where the row has reached its change. That is the sum of the differences reached
only if a row that has reached a change has reached all before it, which is so when the changes
rise. Without that, both solvers find a batch of two changes out of order with a wrong answer. So
the contract has one fact more: the changes rise. `VarkaZoneData.toLocalArgs` promises the order.
The suite holds the arguments that production writes, and those of a batch with no live row, to the
same terms that the proof takes as given. `MASKED_ADD` needs no such fact.

*Eight steps are too much for one claim.* In one claim a lane, neither solver has an answer for
`STEPS_8` in 30 seconds. The value is now claimed once for each count of changes that the row has
reached, the first ones, and one claim more says that every row is in one of these cases. Only that
claim needs the order.

*A step with no mask* (`zoneStepMask` off, row 689) is another kernel, and needs the bound of the
batch's span as a fact. It is not proved here; `zone_step.smt2` proves its formula.

*What the solvers answered on the laptop.* No Java ran for this step: nobody has yet compiled it,
walked a class with it or proved a file it wrote. What was proved is the text of the claims about the
values and the cases, and of the faults, written by a script as the walk writes them, in the dense
and the masked loop and epilogue, from a reading of the lowering. The claims of a kernel about
validity, bounds and the loop are those of the kernels of 4b with one column, and were not run again.

Both solvers hold all 876 claims of the nine kernels and refuse every fault:

| kernel | Z3 at 128, 256, 512 bits, seconds | cvc5, seconds |
| :--- | ---: | ---: |
| `ONE` | under 0.1 each | under 0.1 each |
| `STEPS_2` | 0.1, 0.2, 0.4 | 1, 4, 9 |
| `STEPS_8` | 3, 6, 11 | 9, 26, 63 |

Two things that cvc5 needs. The reference adds each difference in the kernel's order: with the two
sides of that addition exchanged, `STEPS_8` at 128 bits was not done after 11 minutes, against 9 s.
And `GT` for `GE` in the last of eight steps is a fault for which it finds no batch in 30 seconds,
where Z3 finds one in under a second. So the fault of `STEPS_8` is the last step reading the change
of the one before it, which both refuse in under a second.

*Owed to GitHub*: the three suites in a Build, and a run of `varka-fuzz.yml`, which closes the "Done
when". If a class has a call or an instruction that the reading missed, the walk stops and names it.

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

*Written on 1 January 2027, before a run of step 4d on GitHub.*

1. **Held.** 34 rules after 4a, 38 after 4c and 41 after 4d, between 25 and 45.
2. **Held.** Both solvers prove every kernel of 4b, and the nightly job took 15 minutes (4.3).
3. **Half missed, half open.** `STEPS_8` is the slowest of the zone kernels but not of all: `a + b`
   over `int` at 512 bits takes cvc5 267 s on the runner. The scripted claims hold under both solvers, in
   11 s and 63 s at 512 bits; the nightly run decides.
4. **Held so far.** No proof found a wrong answer. Step 4d found a fact that the kernel needs and the
   plan had not stated, the order of a batch's changes. Production gives it.
