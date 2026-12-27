# Reading for milestone 10: the proof systems nearest to Varka's

Read on 26 December 2026, for two questions. What can Varka borrow from other systems that prove
compilers, rewrites and queries? Is what Varka does new enough for a paper? It is read for items 90,
116, 160, 161, 162, 170 and 173. Nothing was installed, built or run. The only code read on 26
December was the wasmtime verifier. Of SQLSolver's repository, `SJTU-IPADS/SQLSolver` at `dcc2a91d`,
the file of Spark query pairs was read and no code. `READING_CONTRACTS.md` (contracts, HaliVer),
`READING_LAYOUTS.md` section 3 (Necula's translation validation), `READING_RATTLE.md` and
`../m7/READING.md` section 11 (Alive2) are not repeated here.

On 27 December 2026 three more papers were read in full (Hydra, dataflow pruning, CoreJIT), the note
was corrected against the reading of JetStream and of the merged record, and three tools that also
use a solver or a proof were added: PyTorch's guard validator, Arm's division proof and QED. Of
code, parts of PyTorch's and Arm's files were read. Nothing was built or run that day either.

Every claim carries how it was checked:

* **[R]** read in the paper, page or source named, as it states it; not checked here;
* **[V]** read in Varka's record;
* **[I]** this note's inference.

## The sources, and the verdicts

"Part" means the sections named were read and the rest was not.

| source | read | verdict | item |
| :--- | :--- | :--- | :--- |
| [Crocus][cro], ASPLOS 2024 | full; references and artifact skimmed | take | rules once, 90 |
| [Arrival][arr], OOPSLA 2025 | full | take | rules once, 90 |
| [Jitterbug][jit], OSDI 2020 | full | take, the design | rules once, 90 |
| [Icarus][ica], SOSP 2024 | full | leave the language | rules once |
| [agni][agn], CAV 2023 | full | take | 160 |
| [VeRA][ver], PLDI 2020 | full, not its long appendix | take | 160, 170 |
| [TurboTV][ttv], ICSE 2024 | full | take its self-test | 90 |
| [wasmtime `isle/veri`][veri] `2984ebe` | README full, 7 files in part | take | rules once |
| [Minotaur][min], arXiv v3 | part: sections 1, 3, 4, 5, 6; 2 in part | take, the method | 161 |
| [Loop-free synthesis][syn], PLDI 2011 | full | take, the method | 161 |
| [Hydride][hyd], ASPLOS 2024 | full | take its search tricks | 161 |
| [SQLSolver][sqs], PACMMOD 2023 | part, and its Spark pairs | leave the tool | 162 |
| [VeriEQL][veq], OOPSLA 2024, arXiv v2 | part | leave the tool | 162 |
| [Width-independent bit vectors][wid], OOPSLA 2025 | full | leave | 116 |
| [GenDB-V][gdb], arXiv v2 | full | cite; nearest property | 173 |
| [JetStream][jet], arXiv v3 | full | cite | 170, 173 |
| [Hydra][hyd2], OOPSLA 2024 | full | take for later | 161, 170 |
| [Dataflow pruning][prn], OOPSLA 2020 | full | take for later | 161, 160 |
| [CoreJIT][cj], POPL 2021 | full | cite; take the shape | 170, 173 |
| [QED][qed], PVLDB 2024 | part: abstract, sections 1, 3.4, 6 | cite | 162, 173 |
| [PyTorch validator][tor] `1b13c14` | part: the validator and its config | cite | 173 |
| [Arm `ddiv` proof][arm] `97362b2` | part: the two file headers | cite | 173 |

The address first given for Arrival, on `contrib.andrew.cmu.edu`, failed its certificate check, so
the authors' [preprint][arr] was read instead.

## 1. Where Varka stands

Varka checks each kernel, not the emitter: translation validation. On the unmerged branch
`varka-684e` at `a4bbef1a2b8`, row 684 part 4b proves fifteen kernels, which are `a + b` and `if(a >
b, a, b)` over `int` and `bigint` and `date_add(d, 7)`, each at 128, 256 and 512 bits. Z3 and cvc5
both prove all of them, 22411 checks in all. Per file, Z3 takes 4 to 111 seconds and cvc5 3 to 253,
run eight at a time. The walk uses 34 rules, tested against the real calls, 13 of them for Varka's
own methods [V]. The branch was still being edited, so these numbers may move. Since then the terms
that the proofs are built from (`VarkaTerm`, `VarkaSmtTerm`) are on master. The tested rules and the
proofs of the kernels are not (row 684 of `../m9/PLAN.md`) [V].

## 2. Crocus: each lowering rule proved once

**What it does** [R]. Cranelift lowers its IR to machine code with rules in a small language, ISLE.
Crocus proves a rule once, for all inputs. A person annotates each term with a `provide` (what it
computes) and a `require` (what must hold to use it). Crocus asks two questions: is there an input
the rule matches, and are both sides equal for every such input. A `require` on the left side is
assumed, and one on the right side must be proved. A rule is checked once for each integer type it
takes. An optional check asks for two different models, to catch a rule that only one input can
reach.

**What it cost and found** [R]. 98 rules in 377 type instantiations, with 136 annotations of about
1000 lines. 349 of the 377 finish within 5 minutes on a laptop. Ten rules, on multiply, divide,
remainder and population count, time out after 6 hours on some types. It reproduced a known
x86-64 CVE scored 9.9 of 10, in under a second with 13 more annotations, and found two new bugs.

**Verdict: take** three things [I].

1. A rule states what it `requires`, and each use must prove it. Row 684's rules already split
   `requires` from `promises` [V]; the same split is what a per-node proof would discharge.
2. The first question, "does any input reach this". Row 684's walk already asks it, as "some
   batch takes the path", which expects `sat` [V]. A per-node proof has to keep it.
3. A counterexample given as inputs a person can run.

## 3. Arrival: chains of rules, and specifications from the vendor

**What it adds** [R]. Real lowerings go through helper rules. Crocus needed a hand-written
specification for a helper, which was trusted where it did not verify inside. Arrival instead
expands a term into every chain of rules that can produce it, and verifies the chain. Chaining is
opt-in, single-rule wrappers apart; a term with a specification of its own is where the chain
stops, and a cyclic term is never chained. It models effects such as loads, stores and traps as a
few state variables, not as memory, on the ground that a lowering typically has at most one load
or store (section 4.1). It derives the machine instructions' specifications from Arm's
own, in ASL; those of the IR, of outside helpers and of three instruction terms are still written
by hand and trusted.

**What it cost and found** [R]. 6,212 expansions and 11,016 type instantiations: 10,807 verified,
27 timed out at 4 hours, 182 did not apply. With cvc5 alone and a 60 second limit, the run takes
about 10 minutes and has 55 timeouts. The timeouts are divisions, remainders and population count.
It found that the overflow check of an 8 or 16 bit signed division compared at 32 bits, across 12
chained rules, in under 9 seconds. **Crocus had claimed that instruction verified.** The authors
give three reasons it missed the bug: traps were outside its specifications, it did not verify
inside the helper, and the hand-written, trusted specification of the helper did not have the bug.

**The public verifier** [R]. Its README says CI caches solver answers, keyed on the rule sources
and the tool versions, and runs on pull requests that touch the rules. The default run leaves out
vector operations and costly divisions. A term with no usable specification is reported as an
error, not dropped. The mid-end rules are 5,134 applicable instantiations, all passing, in about
four minutes. In the code, a set of conditions is assumptions and assertions; the solver is asked
first whether the assumptions can hold at all, then whether an assertion can fail.

**Verdict: take** [I]. Chaining is the answer to the helper problem that Varka will meet: a
specification written by hand for `VarkaChronoLowering` or `VarkaDivisionLowering` as a whole
would be trusted, where the chain of the Vector API calls they emit can be proved. Take also the
query cache keyed on sources and tools, for row 684's nightly job (its plan names none [V]), and
the rule that a node without a specification is an error in the run.

## 4. Could Varka's rules be proved once, and not each kernel?

**In part, yes, and the unit is the emitter's node, not a rule** [I]. ISLE's rules are data: a left
side, a right side, and a tool can read them. Varka's are Java. `VarkaVectorWalk.emitValue` is a
`switch` over the node that writes bytecode as it goes, and leaves the node's vector on the operand
stack [V]. So there is nothing to read; there is code to run. But for one node kind, lane, mode,
width, set of options and context (listed below), what it writes is fixed. The emitter can be run on
a node whose children are unknown leaves, and row 684's walker can walk the fragment. That is one
proof per case, for every tree the case appears in.

**The nearest design is Jitterbug** [R]. It proves, for JITs that translate one BPF instruction at a
time with a `switch`, that each case keeps the program's trace and result, for all registers and
constants. A theorem in Lean says that a right prologue, right instructions and a right epilogue
give a right JIT, and its premises are listed. It found 16 unknown bugs in five deployed JITs. Its
input is a flat list; Varka's is a tree with shared nodes, whose parents can change a child's code
[I]. Its theorem has a limit the paper names: a JIT that fails on every source program passes
(section 4.4) [R], so a proof per node must also say which inputs get code. GenDB-V's induction over
the query tree is the model for that part [I].

**What it needs of the emitter** [I], with what the code does today where it was read [V].

* A node's instructions can be found. The line mark is there, but `InterleaveDecimal` stores one
  child's result between its children, before its mark.
* Children are used through a declared interface. Their vectors are on the stack, but validity
  words, masks and column addresses are in locals.
* What the context changes is a named parameter: dense or masked, epilogue, sharing, dead words,
  wrapping, and the enclosing `IfElse` arms, which are ANDed into a guard.
* An accumulator moves one way. The decline mask is only ORed; the `date_add` range keeps a
  minimum and a maximum.
* What `VarkaRangeAnalysis` decided (a bound on a value, a guard dropped) is a `require` of the
  lowering, and the emitter proves it at each use, as Crocus does on a right side.
* Shared subtrees (CSE), shared word slots and slot reuse are a second argument, about liveness.
  A walk that tracks which slots a node owns could claim part of it.
* A lowering that looks at its child's kind is proved per chain, as Arrival does.
* Constants fixed at emit time (a divisor, a table, a bound) stay per value, unless the proof takes
  them as unknowns with a `require`.

**The smallest experiment** [I], in test code only, on the checked `bigint` add: write the node's
contract; emit the add alone, nested both ways, with a literal, shared by two outputs and under a
`CASE`; cut out its instructions and count the distinct fragments. If they differ in ways nobody
can name, stop. Otherwise prove one fragment from unknown inputs, plant a fault that must fail,
and prove `(a + b) + c` both whole and with the contract in place of the fragment.

The loop, the epilogue and the drivers are one template, proved once over an abstract body.

**A test of the proof itself** [R]. [TurboTV][ttv] is tested by giving it pairs of functions that
return different values and requiring that it does not call them equal (section 7). For Varka
[I]: walk the kernel of one tree against the meaning of another and require a failure, and walk
the trees of the IR fuzzer and report the share the walk refuses, by reason, beside any claim of
coverage.

**What it buys and does not** [I]. Today's proofs cover the trees someone picked. Node proofs would
cover every tree of those nodes, on the argument that the pieces join. That argument would be
written, not solved, and the planning of slots would still be tested. So the whole-kernel proofs
stay, as the check of the joining.

**A second way, in [Icarus][ica]** [R]. It verifies the generator itself, by running it on symbolic
input so that all the code it could emit becomes one program for the solver. It proves safety
(types, memory bounds, guards, registers, calling convention), not values. The emitter would have
to be rewritten in its language, from which the deployed code is extracted: **leave** [I].

**The joining should be written as a lemma** [I]. The walk already claims the first group, the step
to the next, the exit and that other groups are left alone. What is in words is the induction, that
loop and epilogue cover every row, and that a store changes only its group. A lemma whose premises
each name a claim of the walk shows a missing claim as a hole.

## 5. Minotaur: a search for shorter vector code

**How it lists candidates** [R]. From each vector value in LLVM IR it cuts the slice of code that
computes it, loop-free and cut at a depth bound. A candidate is built from the cut's inputs,
operations with holes, x86 intrinsics and unknown constants. Holes are filled recursively up to a
limit on instructions.

**How it prunes** [R]. A candidate that LLVM's cost model prices at or above the original is
dropped, and so are mirror forms of commutative operations. The rest are sorted by cost and
checked with Alive2, unknown constants included, until the time limit. A proved rewrite must then
win on a second estimate, `llvm-mca`'s micro-operations. Answers are cached.

**How long it takes** [R]. One minute a solver query and five an instruction. Compiling SPEC CPU
2017 takes 2,337 minutes with an empty cache and 3 with a full one, against clang's 3; GMP takes
440 and under 1. SPEC gains 1.5 percent on average and 4.5 at most. 512-bit queries time out more
than 256-bit ones. The semantics of 165 intrinsics had to be added, and random testing against
real execution found 14 bugs in them.

**Verdict: take** the method for item 161, not the tool [I]. A spike of 26 and 27 December
(`SPIKE_SOLVER_USES.md`) has since tried a part of it: a solver that fills the constants of a
short shape worked, and one that also wires the operations mostly ran out of time [V]. A small
version needs:

* the alphabet: the lane operations Varka emits, each with its model (item 90) tested against the
  real call, as `VarkaVectorRules` is [V];
* one lane formula with no loop, and a bound on the number of operations;
* unknown constants left to the solver (exists a constant, for all lanes), which is what finds a
  folded divisor or a magic multiplier;
* the filter on test lanes that item 161 plans, before any solver call;
* a cost to prune with. Varka has none that predicts what C2 makes of a Vector API call, so a
  count of calls can only order the list, and a JMH run has to decide each winner.

The last line is the weak one: Minotaur has two static cost models under it and Varka has neither.

**Two papers on the search itself** [R]. Loop-free synthesis gives the solver a multiset of
operations, each used at most once, and a variable for the line each input and output sits on; the
solver finds the wiring, and constants if they are left unknown, by counterexamples. It found all
25 of its bit tricks, of 2 to 16 lines, in 1 second to 46 minutes, and says exhaustive search stops
at about four operations. A person chose the operations, and added to them for the harder tricks.
Hydride searches over instructions learned from the vendors' manuals. Take from it [I]: one lane
first and then the whole vector, small widths first, growing depth, and dropping operations whose
bit operations cannot give the target. It does not say it solves for constants, which item 161's
two targets need.

### 5.1 Hydra: from one rewrite to a general one

**What it does** [R]. A peephole rewrite replaces a few instructions by cheaper ones. [Hydra][hyd2]
takes one such rewrite of LLVM IR, with fixed constants, and makes it general. Its checker is Alive2
(section 2), which calls Z3 (section 8.2). It replaces instructions by fresh variables where the
rewrite stays valid (3.1). It redoes the work at a narrow width such as 4 bits, solving for new
constants, and falls back to the full width if that fails (3.2). It names the constants and writes
some as expressions of others (4.1, 4.2). It finds preconditions (4.3, 5). To weaken a range
precondition it uses binary search. That gives a widest range only locally, since LLVM's ranges may
wrap around and so are not a lattice: two ranges need not have one smallest range that holds both
(5.4). It checks every width up to 64 by enumeration, which is not a proof for every width (6.2). It
generalized 30 of 40 missed optimizations from LLVM's issue tracker (8.6).

**Verdict: take for later** [I]. For item 161: after a search proves a sequence for one divisor,
ask for the sequence's constants as expressions of the divisor, and for the range it needs. That
turns one find into a rule. For item 170: a widest guard is the weakest range precondition, and
binary search on each end of the range finds it, one end at a time; the two ends may interact.
The narrowing step could answer the spike's open point on narrower widths, though calendar
constants are tied to 32 bits. It does not fit as a tool: LLVM IR only, no floating point, no
memory (section 2), and no operations that use vectors explicitly (section 10).

### 5.2 Pruning a search with dataflow facts

**What it does** [R]. The Souper superoptimizer lists candidate programs, then asks Z3 about each. A
candidate may hold unknown constants and holes, which stand for instructions not yet chosen. [This
paper][prn] rejects candidates first, by cheap analyses that conflict. One is known bits: which bits
of a value are always 0 or always 1. On test inputs, the candidate's known bits or range may not
allow the specification's value (sections 3.3, 3.4). A bit that is fixed in the specification may
take both values in the candidate (3.5). An input the specification needs may not matter to the
candidate (3.6). Two test inputs may force different values on one constant (3.7). On 269,113
problems from SPEC CPU 2017 it drops about 65 percent of solver calls (abstract). The run goes from
about 34 hours to about 15 (section 5, Table 2). About ten test inputs are enough, and hand-picked
ones beat random ones. The analyses of known and bivalent bits (bits that can be both) are checked
against every abstract value at 4 bits (section 4).

**Verdict: take for later** [I]. For item 161: once a search has unknown constants, evaluate the
partial program on test lanes by range and known bits before any solver call. For item 160: the
exhaustive check at a small width is a cheap second test of `VarkaRangeAnalysis`, if the width
were a parameter of its code. It does not help the spike's slow part, the solver that chooses the
wiring, since the pruning is for listed candidates. Varka's ranges are signed intervals that do
not wrap, and it has no known-bits analysis.

## 6. SQLSolver and VeriEQL, for the optimizer rules of item 162

| | SQLSolver | VeriEQL |
| :--- | :--- | :--- |
| method | full equivalence, over linear integer arithmetic | bounded: tables of up to N rows |
| Spark rules tested | 127 pairs from Spark's optimizer | none seen; its pairs are Calcite's, |
| | (it proves 114) | the literature's and LeetCode's |
| NULL | not described in the parts read | a pair (is NULL, value), 3-valued logic |
| runtime errors, overflow | not mentioned | not mentioned; integers unbounded |
| other types | strings and reals fall outside its logic | `Int` and `Bool`; dates and strings |
| | | become `Int` with unknown functions |

All cells are [R], except the last clause of "integers unbounded", which is [I].

The 127 pairs are public in the repository. They carry no rule names. Read through, they exercise
constant folding, boolean and NULL simplification, filters pushed through joins and unions, and
removal of redundant sorts, limits and aggregates [I]. A search of them finds no `DATE`, no
`TIMESTAMP` and no division, 31 pairs with a `NULL`, 12 with `CASE` and 5 with `CAST` [I].

**Verdict: leave both tools** [I]. Item 162 asks about rules over dates and integers, with value,
NULL and error in both ANSI modes. Neither models an error, so neither can tell a rewrite that
moves an overflow from one that does not. **Take** two things: the pair encoding of NULL, with a
third flag for "raises", and the pair list as one place to find candidate rules.

## 7. Width-independent bit-vector predicates, for item 116

Decision procedures in Lean for facts about bit vectors at every width, by k-induction, automata
and MBA-Blast [R]. They cover and, or, xor, not, addition, subtraction, left shift and
multiplication by a constant, equality and both orders. They do not cover products of two
variables, right shifts, division, or facts that mix widths. They solve 31 of 31 problems from two
chapters of Hacker's Delight, and up to 31 percent of the LLVM rewrites tried.

**Verdict: leave** [I]. None of the proof files looked at falls inside: they shift right, divide,
multiply two limbs, or widen.

## 8. Range rules: agni and VeRA, for items 160 and 170

Both prove that a compiler's range rule is sound: inputs inside their ranges give an output inside
the output's range [R]. agni checks the Linux kernel's rules for BPF, taken from the C code by
compiling it, and found 27 unknown bugs, which unrelated patches had since fixed. It leaves
multiplication out, since its 64-bit queries time out (section 7). For most of the violations it
also builds a program of at most three instructions that shows the fault. VeRA checks Firefox's,
ported by hand, and the proved port went back into the browser. Neither tests how tight a range is.

**Verdict: take** two things [I].

1. For item 160: list small trees, run `VarkaRangeAnalysis` and `VarkaReferenceEvaluator` on them
   over edge values, and look for a value outside its range. One more operation, with a literal
   picked from the range so that the outer bound is exactly `Int.MaxValue`, turns a hit into a
   query with a wrong answer. Count which rule arms and which side of each compile-time test the
   trees reach [I].
2. `range_analysis.smt2` proves a copy of the rules, which samples tie to the Java [V]. A case the
   Java takes and the copy leaves out is not seen. The proof's cases should cover every arm, and
   should state the claim the compiler acts on: a removed check never overflows.

**Point 2 has happened in Varka** [V]. Reading the code on 26 December, not running a proof, found
that a constant division over an operand whose interval left `int` answered an interval the lane
value was not in, and that a check could be removed although the lanes overflowed. Commits
`c5e0233979f` and `b596f0fe2d4` fix both. The first gave wrong answers to SQL queries; the second
was not reachable from SQL, as far as the reading went. `range_analysis.smt2` now states, for add,
subtract, negate and multiply, that a removed check does not overflow over the lane values [V].

## 9. Is it new?

Searched on 26 December 2026: web searches for translation validation of generated query code,
verified vectorized engines, verification of SIMD code and intrinsics, verified SQL compilers,
proofs of JIT output and of the Java Vector API; and OpenAlex's lists of what cites Crocus,
Arrival, Minotaur, HaliVer and TurboTV (titles read), Necula (filtered by title words) and Alive2
(searched by keyword only). This is a search, not a survey.

| near miss | read | what it does | what differs |
| :--- | :--- | :--- | :--- |
| [Zu67/rattle-research][rr] | page | Spark SQL projections to proved x86 SIMD | see below |
| [TurboTV][ttv] | full | SMT check of V8's optimizer, offline on tests | JavaScript; its IR |
| Crocus, Arrival | above | lowering rules or their chains proved once | ISA rules, no query |
| [Icarus][ica] | full | all code a JIT can emit is safe | not values |
| Jitterbug | above | BPF JITs keep a program's trace and result | not queries |
| agni, VeRA | above | a compiler's range rules are sound | not queries |
| [SafeJIT][sj] | abstract | JIT binaries never crash | not equivalence |
| [DBCert][dbc] | abstract | a proved SQL compiler, in Coq | no vectors; once |
| [GenDB-V][gdb] | full | proved query engines in Rust, by Verus | see below |
| [JetStream][jet] | full | proved query code beside an engine, by Verus | see below |
| [SALTyRN][salt] | abstract | bounded SMT check of Neon to RVV | C kernels, bounded |
| [SIMD loop synthesis][bar], 2013 | abstract | synthesizes SIMD loops with proofs | a compiler |
| [Java Ranger semantics][jr] | abstract | proves a Java tool's path merging | no vectors |
| [Oracle SQL engine][ora], 2009 | abstract | validates query rewrites and plans | no code |
| [LLM-Vectorizer][llv] | abstract | Alive2 checks AVX2 C a model wrote | C, bounded |
| [Jasmin, "Last Mile"][jas] | abstract | proved vectorized crypto, to assembly | by hand |
| Minotaur, Alive2 | above | LLVM rewrites checked | rewrites, not kernels |
| SQLSolver, VeriEQL | above | query against query | no generated code |
| [QED][qed] | part | proves two SQL queries equal, by cvc5 and Z3 | no generated code |
| [CoreJIT][cj] | full | a JIT's speculation passes, in Coq | own IR; not bytecode |
| Hydra | full | Z3 (Alive2) checks general LLVM rewrites | rewrites |
| [PyTorch validator][tor] | part | Z3 checks simplified guards; off by default | no kernels |
| [Arm `ddiv` proof][arm] | part | Gappa and Rocq bound a division's error | one routine |

**The nearest object is Zu67/rattle-research** at `9bd890f`, an unreviewed repository with a paper
draft, first committed on 21 December 2026 [R]. Its compiler takes a live session's optimized plan,
generates a kernel and its proofs per query, and runs it as a separate process on rows collected to
the driver. The draft claims proofs of Spark projections (values, NULLs, ANSI overflow) down to x86
SIMD, for any batch, with a proof per node. 66 of 120 queries are proved as SIMD; agreement with
Spark is tested, not proved. It is not JVM bytecode and does not run in executors.

**Varka is not the first to use a solver or a proof for such ends** [R]. These are examples, not
a full list.

* PyTorch's `TranslationValidator` turns both the unsimplified and the simplified guards of its
  compiler into Z3 terms and asks for a case where the simplified ones pass and the others fail
  (`torch/fx/experimental/validator.py`). It runs only if
  `TORCHDYNAMO_TRANSLATION_VALIDATION` is 1, and a solver's "unknown" only logs a warning.
* Arm's optimized-routines proves the error bound of the approximate quotient in its 32-bit Arm
  double division, with Gappa, and has Rocq check the proof (`fp/auxiliary/ddiv-prove.py`). The
  proof is over a Python copy of the assembly, and the two are matched by printed
  values (the header of `fp/at32/ddiv.S`).
* QED tries to prove that two SQL queries are equal, with NULLs, by asking cvc5 and Z3 (abstract,
  sections 3.4 and 6). No overflow or runtime error is described in the parts read.

**CoreJIT proves that leaving the fast path is safe** [R]. [CoreJIT][cj] models a JIT that
speculates and falls back to unoptimized code, and proves in Coq that whatever a profiler asks for,
the JIT shows only behaviours of the safe source program (section 3). Its `Anchor` marks a point
where going back is always correct, and an `Assume` placed later must have no side effect in between
(4.4.5); the guard itself must evaluate without an error (4.4.2). The back end to native code is not
proved (sections 1, 5.2). **Take** the shape for items 170 and 173 [I]: a Varka batch that declines
is such a fall-back. Declining more is always safe and only costs speed; declining less needs a
proof. The claim to state is that a declined batch leaves nothing behind and that the guard itself
raises no error. One difference: CoreJIT derives the fast code from the guard, while Varka must fit
the guard to code it already has. It does not fit as a tool: a proof assistant, its own small IR and
no vectors. No item of the catalogue asks for it directly.

**The nearest property is in GenDB-V and JetStream** [R]. GenDB-V, a preprint, proves query code in
Rust that agents write ahead of time, for every database the schema allows, with NULLs, errors and
overflow, against its own specification of SQL. JetStream does so for code that runs beside an
existing engine, against a specification a trusted translator derives from the SQL. It takes NULLs
only where two-valued logic agrees (section 5.1). Its arithmetic is exact, rounding to the result
type is trusted output code, and the only runtime error it models is division by zero (5.1), so it
gives no precedent for proving overflow errors; where no right answer fits the result types, its
`execute` may decline (5.2). It also proves limits on declining (Theorem 5.5, section 5.4). They
hold for the accelerator and not its store. For every database the engine can store, the build never
declines. A query declines only when it has no answer or none fits the result types. An update
declines only past a fixed history bound. Its scans and glue, written by an agent, are assumed and
tested, not proved (Table 2), as Varka's matching of tree to SQL is by hand. Both trust the Rust
compiler. The SIMD that JetStream reports is in its unproved accelerators (sections 6.2, 6.5), and
no proved vector code was found in either system.

This search found no work that verifies code written against Java's Vector API.

**What would be new:** as far as this search shows, nobody has checked the JVM bytecode a query
engine generates over Java's Vector API against the meaning of its expression tree (values, NULLs
and when it hands a batch back), for every row count up to 2^31 - 1 less one lane group. The rules
for the Vector API are tested, not proved, and the tree is matched to the SQL by hand [V].

**What may not be claimed as new:** using a solver or a proof assistant on an engine's or a
compiler's code, proved query code, its NULLs and overflow, a proved decline or fall-back, or a
proof per query or per node. What is new is the object checked [I].

That sentence holds today only for the fifteen kernels of section 1, on a branch not yet merged,
with the step from one loop turn to the whole kernel argued in words [V]. A paper would need more:
the node proofs of section 4, coverage of most of what Varka emits, or bugs the method found [I].

## 10. Where it could go

Dates and limits were read on the venue's own page on 26 December 2026, except where a row says
a page was refused. "None on the page" means the page read has no rule; the publisher may have
one. For a closed call, the next one was not looked for unless the row says so.

| kind | venue | next deadline | pages | AI-written text |
| :--- | :--- | :--- | :--- | :--- |
| talk | [Data + AI Summit][dais], June 2027 | open; no date given | - | none on the page |
| talk | [FOSDEM][fos], 30-31 January 2027 | main track closed 16 November | - | not read |
| talk | [JVM Language Summit][jvm] | page refused; a search found no 2027 call | - | not read |
| talk | [Community Over Code][coc] | its page lists no 2027 event | - | none on the page |
| experience | [CAV 2027][cav], industrial or case study | **20 January 2027** | 10 | Springer's |
| industrial | [VLDB 2027][vldbi] | **15 March 2027** | 12 + refs | none on the page |
| industrial | [SIGMOD 2027][sigi] | closed 24 November 2026 | 12 + refs | none on the page |
| research | [OOPSLA 2027][oop], round 2 | **7 April 2027** | 23 | ACM's policy |
| research | [PVLDB vol. 20][pvd] | 1 February, 1 March 2027 | 12 + refs | none on the page |
| research | [SIGMOD 2027][sigr] | all four rounds closed | 12 + refs | ACM's policy |
| workshop | [DBTest][dbt] | 2027 not posted (2026: 20 March) | 4-6 | none on the page |
| workshop | [DaMoN][dam] | 2027 not posted (2026: 20 February) | 6 | none on the page |
| workshop | [WAVE 2027][wave] | closed 28 October 2026 | 2-6 | none on the page |

PVLDB wants the abstract by the 25th of the month before. Every page limit leaves out references;
[PVLDB's][pvs] are in its guidelines. CAV's 10 pages also leave out appendices; the paper is in
LNCS format and need not be anonymous.

**The AI rules** [R]. OOPSLA follows the ACM Policy on Authorship, and its FAQ answers "May I use
AI tools to write my paper?" with "Yes, within the policy above; you remain responsible for every
claim and reference and for the paper being readable." References that do not exist are grounds
for desk rejection. [ICFP 2027's page][icfp] quotes the current ACM policy: help with writing no
longer has to be disclosed, but a use of AI in the research itself must be described in detail.
**That second part applies to Varka**, whose code and proofs are written with AI tools [I]. CAV
says Springer's "AI Authorship" guidelines apply and asks for an AI declaration. **Neither ACM's
nor Springer's own text was read:** both sites refused the fetch. Item 173 asks for the venue's
rule to be read before the draft, so that is still to do.

**Which fits** [I]. CAV's industrial and case study category asks for reports of formal verification
applied to a domain, and 10 pages suit the evidence. It is 25 days away, and by then only a paper
without the zone kernels is likely. A VLDB industrial paper is single-blind, welcomes open-source
systems and needs one author with a non-academic affiliation. OOPSLA's round 2 leaves the most
time. A talk needs none of the missing work.

## 11. What it changes in the record

Nothing is filed by this note. For the items it was read for:

* item 173: cite the near misses of section 9, rattle-research, GenDB-V and JetStream first;
  say that PyTorch, Arm and QED use solvers or proofs too, and that the range bugs of section 8
  were found by reading, not by a proof;
* item 170: say for each guard when a decline is allowed, as JetStream does, and find the widest
  range by binary search (section 5.1);
* item 160: the recipe of section 8;
* item 161: the order enumerate, filter, prove, then measure; unknown constants; no static cost;
  then generalize over the constant (section 5.1) and prune before the solver (5.2);
* item 162: write the encoding in Varka, with value, NULL and "raises"; neither tool fits;
* item 116: width-independent procedures lack right shift, division and mixed widths;
* a proof per emitter node (section 4) fits no item read here. It could be a part of item 90, or a
  row of its own, after row 684's parts; its first step is to check the list of conditions on one
  node.

[cro]: https://par.nsf.gov/biblio/10546563
[arr]: https://cs.wellesley.edu/~avh/scaling-isa-preprint.pdf
[veri]: https://github.com/bytecodealliance/wasmtime/tree/main/cranelift/isle/veri
[min]: https://arxiv.org/abs/2306.00229
[sqs]: https://par.nsf.gov/servlets/purl/10548354
[veq]: https://arxiv.org/abs/2403.03193
[wid]: https://doi.org/10.1145/3763148
[ica]: https://www.cs.utexas.edu/~hovav/dist/icarus.pdf
[jit]: https://www.usenix.org/conference/osdi20/presentation/nelson
[agn]: https://doi.org/10.1007/978-3-031-37709-9_12
[ver]: https://doi.org/10.1145/3385412.3385968
[syn]: https://doi.org/10.1145/1993498.1993506
[hyd]: https://doi.org/10.1145/3620665.3640385
[jet]: https://arxiv.org/abs/2610.20527
[hyd2]: https://doi.org/10.1145/3649837
[prn]: https://doi.org/10.1145/3428245
[cj]: https://doi.org/10.1145/3434327
[qed]: https://vldb.org/pvldb/vol17/p3602-wang.pdf
[tor]: https://github.com/pytorch/pytorch/blob/1b13c14625d/torch/fx/experimental/validator.py
[arm]: https://github.com/ARM-software/optimized-routines/blob/97362b2/fp/auxiliary/ddiv-prove.py
[rr]: https://github.com/Zu67/rattle-research
[ttv]: https://prosys.kaist.ac.kr/publications/icse24.pdf
[sj]: https://arxiv.org/abs/2611.28436
[dbc]: https://arxiv.org/abs/2203.08941
[gdb]: https://arxiv.org/abs/2611.02779
[llv]: https://arxiv.org/abs/2406.04693
[salt]: https://arxiv.org/abs/2612.01113
[bar]: https://doi.org/10.1145/2442516.2442529
[jr]: https://arxiv.org/abs/2608.04513
[ora]: https://doi.org/10.1145/1594156.1594161
[jvm]: https://openjdk.org/projects/mlvm/jvmlangsummit/
[coc]: https://communityovercode.apache.org/
[icfp]: https://icfp27.sigplan.org/track/icfp-2027-icfp-papers
[jas]: https://arxiv.org/abs/1904.04606
[dais]: https://www.databricks.com/dataaisummit
[fos]: https://fosdem.org/2027/calendar/
[cav]: https://conferences.i-cav.org/2027/cfp/
[vldbi]: https://www.vldb.org/2027/call-for-industrial-track.html
[sigi]: https://2027.sigmodconf.hosting.acm.org/calls_industrial_track_papers.shtml
[oop]: https://conf.researchr.org/track/splash-2027/splashoopsla2027
[pvd]: https://www.vldb.org/2027/important-dates.html
[pvs]: https://www.vldb.org/pvldb/volumes/20/submission/
[sigr]: https://2027.sigmodconf.hosting.acm.org/calls_papers_sigmod_research.shtml
[dbt]: https://dbtest-workshop.github.io/
[dam]: https://damon-db.org/
[wave]: https://popl27.sigplan.org/home/wave-2027
