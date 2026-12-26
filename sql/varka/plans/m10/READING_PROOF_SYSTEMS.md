# Reading for milestone 10: the proof systems nearest to Varka's

Read on 26 December 2026, for two questions. What can Varka borrow from other systems that prove
compilers, rewrites and queries? Is what Varka does new enough for a paper? It is read for items
90, 116, 161, 162 and 173. Nothing was installed, built or run. The only code read was the
wasmtime verifier. Of SQLSolver's repository, `SJTU-IPADS/SQLSolver` at `dcc2a91d`, the file of
Spark query pairs was read and no code. `READING_CONTRACTS.md` (contracts, Necula's translation
validation, HaliVer), `READING_RATTLE.md` and `../m7/READING.md` section 11 (Alive2) are not
repeated here.

Every claim carries how it was checked:

* **[R]** read in the paper, page or source named, as it states it; not checked here;
* **[V]** read in Varka's record;
* **[I]** this note's inference.

## The sources, and the verdicts

"Part" means the sections named were read and the rest was not.

| source | read | verdict | item |
| :--- | :--- | :--- | :--- |
| [Crocus][cro], ASPLOS 2024 | full; references and artifact skimmed | take | rules once, 90 |
| [Arrival][arr], OOPSLA 2025 | part: sections 1-4, 5.1, 5.2, 6-8 | take | rules once, 90 |
| [wasmtime `isle/veri`][veri] `2984ebe` | README full, 7 files in part | take | rules once |
| [Minotaur][min], arXiv v3 | part: sections 1, 3, 4, 5, 6; 2 in part | take, the method | 161 |
| [SQLSolver][sqs], PACMMOD 2023 | part, and its Spark pairs | leave the tool | 162 |
| [VeriEQL][veq], OOPSLA 2024, arXiv v2 | part | leave the tool | 162 |
| [Width-independent bit vectors][wid], OOPSLA 2025 | abstract only | leave | 116 |

The address first given for Arrival, on `contrib.andrew.cmu.edu`, failed its certificate check, so
the authors' [preprint][arr] was read instead.

## 1. Where Varka stands

Varka checks each kernel, not the emitter: translation validation. On the unmerged branch
`varka-684e` at `a4bbef1a2b8`, row 684 part 4b proves fifteen kernels, which are `a + b` and
`if(a > b, a, b)` over `int` and `bigint` and `date_add(d, 7)`, each at 128, 256 and 512 bits.
Z3 and cvc5 both prove all of them, 22411 checks in all. The times per file run from 3 to 111
seconds for Z3 at its worst width and to 253 seconds for cvc5. The walk uses 34 rules, tested
against the real calls, 13 of them for Varka's own methods [V]. The branch is still being edited,
so these numbers may move.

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
specification for each helper, and each was trusted. Arrival instead expands a term into every
chain of rules that can produce it, and verifies the chain. A person says per term whether to
chain; a term with a specification of its own is where the chain stops. It models effects such as
loads, stores and traps as a few state variables, not as memory. It derives the machine
instructions' specifications from Arm's own, in ASL.

**What it cost and found** [R]. 6,212 expansions and 11,016 type instantiations: 10,807 verified,
27 timed out at 4 hours, 182 did not apply. With cvc5 alone and a 60 second limit, the run takes
about 10 minutes and has 55 timeouts. The timeouts are divisions, remainders and population
count. It found an overflow check missing from a narrow signed division, across 12 chained rules,
in under 9 seconds. **Crocus had claimed that instruction verified.** The authors give three
reasons it missed the bug: traps were outside its specifications, it did not verify inside the
helper, and the hand-written, trusted specification of the helper did not have the bug.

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

**In part, yes, and the unit is the emitter's node, not a rule** [I]. ISLE's rules are data: a
left side, a right side, and a tool can read them. Varka's are Java. `VarkaVectorWalk.emitValue` is
a `switch` over the node that writes bytecode as it goes, and leaves the node's vector on the
operand stack [V]. So there is nothing to read; there is code to run. But for one node kind, lane,
mode, width and set of options, what it writes is fixed. The emitter can be run on a node whose
children are unknown leaves, and row 684's walker can walk the fragment. That is one proof per
case, for every tree the case appears in.

**What it needs of the emitter** [I]. Each line is a condition to check, not one known to hold.

* A fragment takes its operands from the stack only, and leaves one result.
* It writes only its own locals, validity words and the decline accumulator, and the accumulator
  is only ever ORed into.
* The validity word of a node is a function of its children's words and of its own lanes.
* What `VarkaRangeAnalysis` decided (a bound on a value, a guard dropped) is a `require` of the
  lowering, and the emitter proves it at each use, as Crocus does on a right side.
* Shared subtrees (CSE), shared word slots and slot reuse are a second argument, about liveness.
  A fragment proof says nothing about them.
* A lowering that looks at its child's kind is proved per chain, as Arrival does. The walk has few
  such places: `WordConst`, the decimal column and word nodes, `BoolColumn` [V].
* Constants fixed at emit time (a divisor, a table, a bound) stay per value, unless the proof takes
  them as unknowns with a `require`.

The loop, the epilogue and the drivers are one template, proved once over an abstract body.

**What it buys and does not** [I]. Today's proofs cover the trees someone picked. Node proofs would
cover every tree of those nodes, on the argument that the pieces join. That argument would be
written, not solved, and the planning of slots would still be tested. So the whole-kernel proofs
stay, as the check of the joining.

**A second way, in [Icarus][ica]** (abstract and introduction read) [R]. It verifies the generator
itself, by running it on symbolic input so that all the code it could emit becomes one program for
the solver. It proves memory safety of JIT code, not that values are right. For Varka this means a
second implementation of the emitter in a verification language: **leave** [I].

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

**Verdict: take** the method for item 161, not the tool [I]. A small version needs:

* the alphabet: the lane operations Varka emits, each with its model (item 90) tested against the
  real call, as `VarkaVectorRules` is [V];
* one lane formula with no loop, and a bound on the number of operations;
* unknown constants left to the solver (exists a constant, for all lanes), which is what finds a
  folded divisor or a magic multiplier;
* the filter on test lanes that item 161 plans, before any solver call;
* a cost to prune with. Varka has none that predicts what C2 makes of a Vector API call, so a
  count of calls can only order the list, and a JMH run has to decide each winner.

The last line is the weak one: Minotaur has two static cost models under it and Varka has neither.

## 6. SQLSolver and VeriEQL, for the optimizer rules of item 162

| | SQLSolver | VeriEQL |
| :--- | :--- | :--- |
| method | full equivalence, over linear integer arithmetic | bounded: tables of up to N rows |
| Spark rules tested | 127 pairs from Spark's optimizer | none seen; its pairs are Calcite's, |
| | (it proves 114) | the literature's and LeetCode's |
| NULL | an `IsNull` predicate | a pair (is NULL, value), 3-valued logic |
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

From the abstract [R]: decision procedures in Lean for facts about bit vectors at every width, by
k-induction, automata and MBA-Blast. They solve all of Hacker's Delight's problems and up to 27
percent of LLVM's peephole rewrites.

**Verdict: leave** [I]. Item 116's first claim is at one width, 64, and is hard because it
multiplies. I do not expect these procedures to reach it. The full text was not read (the
publisher refused the fetch), so read it before ruling it out for the 128-bit decimals.

## 8. Is it new?

Searched on 26 December 2026: web searches for translation validation of generated query code,
verified vectorized engines, verification of SIMD code and intrinsics, verified SQL compilers,
proofs of JIT output and of the Java Vector API; and OpenAlex's lists of what cites Crocus,
Arrival, Minotaur, HaliVer and TurboTV (titles read), Necula (filtered by title words) and Alive2
(searched by keyword only). This is a search, not a survey.

| near miss | read | what it does | what differs |
| :--- | :--- | :--- | :--- |
| [Zu67/rattle-research][rr] | page | Spark SQL projections to proved x86 SIMD | see below |
| [TurboTV][ttv] | abstract | SMT check of each V8 compilation | JavaScript; its IR |
| Crocus, Arrival | above | each lowering rule proved once | ISA rules, no query |
| [Icarus][ica] | part | all code a JIT can emit is memory safe | not values |
| Jitterbug, VeRA | Arrival's summary | a BPF JIT; a JIT's range rules | not queries |
| [SafeJIT][sj] | abstract | JIT binaries never crash | not equivalence |
| [DBCert][dbc] | abstract | a proved SQL compiler, in Coq | no vectors; once |
| [GenDB-V][gdb] | part | proved query engines in Rust, by Verus | no SIMD found |
| [SALTyRN][salt] | abstract | bounded SMT check of Neon to RVV | C kernels, bounded |
| [SIMD loop synthesis][bar], 2013 | abstract | synthesizes SIMD loops with proofs | a compiler |
| [Java Ranger semantics][jr] | abstract | proves a Java tool's path merging | no vectors |
| [Oracle SQL engine][ora], 2009 | abstract | validates query rewrites and plans | no code |
| [LLM-Vectorizer][llv] | abstract | Alive2 checks AVX2 C a model wrote | C, bounded |
| [Jasmin, "Last Mile"][jas] | abstract | proved vectorized crypto, to assembly | by hand |
| Minotaur, Alive2 | above | LLVM rewrites checked | rewrites, not kernels |
| SQLSolver, VeriEQL | above | query against query | no generated code |

**The nearest is Zu67/rattle-research**, an unreviewed repository [R]. It compiles Spark SQL
projections to x86 SIMD with proofs, 66 of 120 proved end to end as SIMD, and says agreement with
Spark SQL is tested, not proved. It builds standalone executables in Rattle's language; it is not
the code an engine generates and runs, and not the JVM. A paper must cite it and say so.

No work was found that verifies code written against Java's Vector API.

**What would be new:** as far as this search shows, nobody has checked that the JVM bytecode a
query engine generates over Java's Vector API computes its SQL expression (values, NULLs and when
it hands a batch back) for every row count up to the stated bound, with two SMT solvers, one file
per kernel. The method is not new; the object checked is [I].

That sentence holds today only for the fifteen kernels of section 1, on a branch not yet merged,
with the step from one loop turn to the whole kernel argued in words [V]. It is enough for an
experience paper once the planted faults and the zone kernels are in. A research paper would need
more: the node proofs of section 4, or coverage of most of what Varka emits [I].

## 9. Where it could go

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
| research | [PVLDB vol. 20][pvd] | 1 January, February, March 2027 | 12 + refs | none on the page |
| research | [SIGMOD 2027][sigr] | all four rounds closed | 12 + refs | ACM's policy |
| workshop | [DBTest][dbt] | 2027 not posted (2026: 20 March) | 4-6 | none on the page |
| workshop | [DaMoN][dam] | 2027 not posted (2026: 20 February) | 6 | none on the page |
| workshop | [WAVE 2027][wave] | closed 28 October 2026 | 2-6 | none on the page |

Every page limit leaves out references; [PVLDB's][pvs] are in its guidelines. CAV's 10 pages
also leave out appendices; the paper is in LNCS format and need not be anonymous.

**The AI rules** [R]. OOPSLA follows the ACM Policy on Authorship, and its FAQ answers "May I use
AI tools to write my paper?" with "Yes, within the policy above; you remain responsible for every
claim and reference and for the paper being readable." References that do not exist are grounds
for desk rejection. [ICFP 2027's page][icfp] quotes the current ACM policy: help with writing no
longer has to be disclosed, but a use of AI in the research itself must be described in detail.
**That second part applies to Varka**, whose code and proofs are written with AI tools [I]. CAV
says Springer's "AI Authorship" guidelines apply and asks for an AI declaration. **Neither ACM's
nor Springer's own text was read:** both sites refused the fetch. Item 173 asks for the venue's
rule to be read before the draft, so that is still to do.

**Which fits** [I]. CAV's industrial and case study category is the closest: it asks for reports of
formal verification applied to a domain, and 10 pages suit the evidence there is. It is 25 days
away. If that is too soon, OOPSLA's round 2, or a VLDB industrial paper, which would have to show
a system in use. A talk needs none of the missing work.

## 10. What it changes in the record

Nothing is filed by this note. For the items it was read for:

* item 173: cite the near misses of section 8, rattle-research first;
* item 161: the order enumerate, filter, prove, then measure; unknown constants; no static cost;
* item 162: write the encoding in Varka, with value, NULL and "raises"; neither tool fits;
* item 116: unchanged;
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
