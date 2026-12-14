# VARKA-781: when C2 boxes Vector API values in Varka kernels (13 December 2026)

The four incidents: (1) row 770's first draft emitted `sinh(x)+cosh(x)+tanh(x)` as one kernel of 9,016 bytes under a raised `methodByteBudget` and its benchmark read about 101 MB a pass (VARKA-770.md 3.4 records the composite withdrawn); (2) row 772b's gather benchmark read 3.9, 5.9, 7.9 and 39 MB a pass at 128 bits for 2, 3, 4 and 20 lookups; (3) row 770b's `atan2` port arm did not settle in C2 at 2 lanes; (4) row 759's preview found a helper taking the vector boxed 1.87 MB a pass. The benchmark readings of (1) and (2) are from the builders' local dry runs, not committed.

Laptop: Ryzen AI 9 (AVX-512), JDK 25.0.5.1; HotSpot source /home/max/proj/openjdk-build/jdk25. Bytes per call =
one run over 1024 rows (the benchmarks' pass is 16384 rows: x16). The probes and JIT logs were kept in the lead's scratch directory, ~/varka-ops/scratch/boxing.

Two kinds of "boxing": (1) C2 has not compiled the loop (interpreter boxes every op, ~6 KB/row); (2) C2 compiled
it but a Vector API call has no intrinsic, so the Java fallback allocates (2-lane masks on x86; vectors across a
non-inlined call). Escape analysis failing on an intrinsified tree never appeared.

| cause | where | bytes/call | C2 reason | incident |
|---|---|---|---|---|
| A. mask/blend/compare/mask cast/broadcast over 2 lanes (long, double, or int at 64 bits) | x86 at 2 lanes only | sinh masked 3.05 MB at 2 lanes vs 56 B at 8; atan2 port 3.76 MB vs 56 B | PrintIntrinsics: `not supported: comp/3 vlen=2 etype=long ismask=usestore`, `blend vlen=2`, `broadcast vlen=2`; cpu/x86/x86.ad:1741 via share/opto/vectorIntrinsics.cpp | 3, 1 at 128 bits |
| B. DoubleVector.fromArray(..., indexMap, ...) | x86 at 2 doubles only | 240 B per lookup per vector (~1.97 MB/lookup/pass), matches 772b's 3.9/5.9/7.9/39 MB | gather intrinsifies; the library's VectorIntrinsics.checkIndex bounds check builds a 2-lane int mask (cause A on etype=int); 0 B with -Djdk.incubator.vector.VECTOR_ACCESS_OOB_CHECK=0 (diagnosis only) | 2 |
| C. loop method over 8000 bytes, DontCompileHugeMethods on | every width | composite loopMasked0 (9,016 B): 6.40 MB/call at 512 bits, never settles; with -XX:-DontCompileHugeMethods 416 B at 512 and 256 | never submitted for compilation (comp512_huge.log) | 1 |
| D. same composite at 2 lanes, flag on | 128 bits | 6.59 MB, unstable after 200 s | A plus slow tier-4 (~60 s for one sinh loop at 2 lanes vs 0.4 s at 512) | 1 at 128, 3 |
| E. helper taking/returning a vector, not inlined | all | 192 B per vector; a rare call boxes the loop-carried accumulator every iteration | PrintInlining: hot method too big (FreqInlineSize 325) / callee is too large | 4 |
| F. vectors across a back-edge/phi | all | 0 | not a cause | - |
| G/H. huge serial chain, node limits | probe | - | 10.7 KB chain: C1 out of virtual registers, C2 MaxLabelRootDepth; no shipped shape | - |

Settling: sinh alone at 512 bits reads 3.8 MB/call for 8 s, then 56 B. C1 refuses these loops; a reading before
tier 4 looks exactly like incident 1.

Incidents: 1 (101 MB) = C at 512 and 256 bits (6.40 MB x 16 = 102 MB), and A plus D at 128 bits: check the forked JVM carried -XX:-DontCompileHugeMethods;
"each single port allocates 0" holds at 512/256 only (sinh at 128 bits: 3 MB). 2 = B. 3 = A + D. 4 = E.

Proposed rules (and today's enforcement):
1. No mask/blend at 2 lanes on x86, incl. the int half: enforced on the compiler path by
   DeclineSink.twoLaneMasksFallBack (read by VarkaMathCompiler.portAllowed and VarkaKernelPlan.admit); not on the
   builder path (VarkaLoopEmitter.emit with hand-built IR, how incident 3 ran): benchmark helpers should assert it
   or label the arm.
2. Gather only at >= 4 doubles on x86 UseAVX>=2: AUTO (VarkaTableLookup.gatherPays) does; forced GATHER does not -
   refuse it at a baked 2-lane double species; reason: the library's bounds-check mask. aarch64 without SVE has no gather
   intrinsic (aarch64_vector.ad:181-184, UseSVE == 0): gatherPays false there.
3. Loop methods under 8000 bytes unless the JVM provably carries -XX:-DontCompileHugeMethods: the raised
   methodByteBudget bypass should refuse or fail the allocation note otherwise. No sub-8000 ceiling needed.
4. Read allocation only after a tier-4 nmethod and stable bytes (the tests' Settle record, VarkaEmitterTestSupport, settles on tier 4 and steady drive time, not on bytes); an unsettled arm reports "did not
   settle", not a number.
5. Never pass a vector across a method boundary: emitted loops comply; add a class-file scan for
   jdk/incubator/vector descriptors outside loop methods.
6. Extend width_audit.json / VarkaWidthAuditSuite with the 2-lane int mask (row 374 says int is unaffected: true
   at 4 lanes, not at 2).

Limits: real 772b/770b benchmarks not rerun (matched by probe); 772b's 640 B at 512 bits did not reproduce;
aarch64 from source only; row 374's account holds, B's mechanism and C's reproduction are new.
