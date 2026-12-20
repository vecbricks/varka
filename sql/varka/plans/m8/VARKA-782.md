# VARKA-782: a side post, the haversine distance fused step by step

## 1. Where this came from

Row 782 of `m8/PLAN.md`, filed 13 December 2026 from the owner's question after the post "Eight
lanes at once" (`POST_AVX512.md`): which real queries does a fused kernel win. It moved to
`m10/SCOPE.md` item 142 on 14 December 2026 and came back on 15 December 2026 by the owner's
word, with a draft written now, before row 774's ports and before the committed runs that follow
row 789's fix.

## 2. The admission check, done

What has to be true: every number in the post is in a committed file, and the story the post
tells is what those files say. Checked on `origin/master` at `d4ea0ffd732`:

1. The committed haversine runs (`VarkaHaversineBenchmark-jdk25-runner-*`, plain and
   `-ceilings`) were all taken at commits before row 789's fix: their provenance names
   `7497070cc52`, `60418cfae76` and `68dc2efe4ed`, none of which holds `1e48440698b` (789's
   emitter change; merged as #2182 on 13 December 2026). So no committed run measures the fixed
   kernel on an EPYC or Arm host.
2. The only measure of the fix is the laptop probe in `results/VARKA-789-chained-lane-calls.md`
   (a mechanism reading, noise of 25 percent), and the row's "0.7 to 1.6 times stock" line, which
   no results file holds.
3. After-fix runs are dispatched on master `d4ea0ffd732`: `VarkaHaversineBenchmark` on the
   EPYC 7763 (run 49459922388), the 9V45 at 512 bits (49459926992) and at 256 bits (49459931218),
   and `VarkaHyperbolicPortBenchmark` on the 7763 (49459935481) and the 9V45 (49459940483).

## 3. The design

### 3.1 The post

`POST_HAVERSINE.md`. Question: Varka's first kernel for the haversine distance was slower than
stock Spark's codegen on x86, bit for bit the same answers; why, what fixed it, and what is left.

Story, one idea a section: the query; stock Spark's codegen; the first kernel, slower; the chain
of per-lane calls; the fix; what the ceilings say is left, and what sin and cos ports would buy.

Figures, new scripts `figures/fig82-*.py` to `fig85-*.py` on `rough.py`, each reading its numbers
from the committed file and asserting them: the query's five calls; the three arms on four hosts;
the chain against independent reads; the ceilings.

### 3.2 What is deliberately unchanged

Every benchmark, plan result and the emitter.

## 4. Files

| file | what |
|---|---|
| `m8/POST_HAVERSINE.md` | the draft |
| `figures/fig82-*.py` to `fig92-*.py` (no fig87), `figures/svg/` | the figures |
| `m8/PLAN.md`, `m10/SCOPE.md` | the row moves back |

## 5. Tests, and what each is for

`dev/varka_quote_check.py` (every decimal quoted traces to a committed file) and each figure
script's assertions.

## 6. The measurement

None new. The runs of section 2, point 3, are owed to the post, not dispatched by it.

## 7. Risks

The post's after-fix claim rests on a laptop probe until those runs land.

## 8. Sequencing

Row move and this plan; the figures; the draft; the page.

## 9. Outcome

*Correction to section 2, 15 December 2026, later:* the after-fix runs landed (row 789's plan file lists them),
and the draft quotes them: the kernel went from up to 1.45 times stock's time to about 0.64 to
0.71 of it. The draft is `POST_HAVERSINE.md`, its figures `fig82` to `fig85`. Left: the owner's
word to publish.

*16 December 2026:* the Arm run after the fix landed (run 49466540178, master `d4ea0ffd732`,
`-arm-2`; it drew a Neoverse V3, the run before a N2). At two lanes the kernel is 0.93 of stock's
time against 0.95 before; the draft and figure 83 say so and name the two cores.

*17 December 2026:* by the owner's word of that day, the draft takes row 784b's runs
(`-784b-` files: runs 49860826986, 49906255482, 49915482553) and is written for Spark developers
arriving from LinkedIn. The strip (`stripCalls`) is the second fix, with its own section, a
three-loop outline and figure 86 (`fig86-two-fixes-by-host.py`: before, first fix, second fix and
the second fix with `atan2` as vector code, each bar against Spark in its own run, every bar
after "before" from one run per host); figure 85 and Table 1 read the `-784b-` runs alone; new
sections say what exactness costs and what carries over. Owed before publication, in the draft's
`[OWED]` line: `stripCalls` on by default (#2241), a rerun of the three EPYC hosts after #2241's
plane layout, and a Neoverse N2 run of the strip with `atan2` as vector code.

*18 December 2026:* by the owner's word, the draft leads with row 774's exact vector `sin` and
`cos` (a new third step, Figure 6, `fig87-exact-vector-sin-cos.py`, a stub that stops until the
master rerun's `-774` files are committed), says `atan2` stays a per-lane call, and compares the
strip with the Arm N2 run of #2254. The `stripCalls` default (#2241) is held until 774 ships, so
its owed items are gone. Owed, in the draft's `[OWED]` line: the rerun on master after 774 merges
(the 774 numbers are diagnostic, on an old base) and #2254's file on master.

Done when: published; every number from a committed file; the `[OWED]` markers resolved by the
rerun on master after row 774 merges (three EPYC hosts, `-774` files, which draw fig87) and by
#2254's Arm file on master; the address recorded in row 782.

*20 December 2026:* rewritten for experienced Spark users by the owner's request; outline and cold read in the lead's scratch.

*20 December 2026, later:* by the owner's word the post leads with the AVX-512 server (EPYC 9V45
at 512 bits, run 50626076480 on master after 774d) and goes out on the numbers committed now:
the exact vector `sin` and `cos` read 2.2 times as fast as Spark there; the other servers' cells
of that column say "not measured", the host-by-host figure (fig87) is dropped, and the `[OWED]`
line is gone. On an AVX2-only server the vector `sin` and `cos` lost in this query, so part 774e
keeps the `Math` call below AVX-512; the post states that behaviour without a number, since the
7763 runs of 20 December lacked the vfdlibm inline flag and are being redone.
