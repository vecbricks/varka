# Milestone 15: scalar loops inside the kernels

*Scope, 2 January 2027. The owner asked where Varka still falls back to code that Janino compiles,
and whether the Class-File API can replace it over scalar values, and decided on two separate
milestones: this one, and milestone 16 for code of one row. It starts after milestone 14, whose
plan comes in a pull request of its own. No row of it has a number yet.*

## 1. The question

A Varka kernel computes with vectors. Where vectors lose to Spark, or cannot be exact, the
expression or the whole batch goes to Spark's row code. Can the kernel do that work itself, in a
scalar loop over the same columns, a batch in and a batch out?

It can in principle. Two such loops are written. `stripCalls` runs a library call row by row inside
a vector kernel, and is on by default. The other is a whole scalar body for one kind of kernel, the
copy of a column of nanosecond timestamps; it is not merged yet, and is off.

## 2. What it is for, in order

| | Case | How much of it | What is known |
| :--- | :--- | :--- | :--- |
| 1 | Entries of a supported type not fused, or only in part, whatever the vector width: an interval times or over a column, `%`, `mod` and `pmod` of more types, `div`, `width_bucket` | 39 of the 158 open pairs of a function and a type (`m9/census.tsv`) | each leaves a projection of Spark's beside the kernel, for every batch |
| 2 | Batches that a kernel declines although Spark answers: a value past an exact range, a double near the end of its digits, one far date among ordinary timestamps | 9 of the 14 named reasons for a decline; for some of them Spark raises on other rows | one row sends its whole batch away; how often is not measured |
| 3 | Forms that Varka refuses where a vector holds two 64-bit lanes, since they would be slower than Spark | 255 of 1104 forms (`VARKA-612-refused.txt`), 102 of them over decimals | a 128-bit decimal as a scalar loop costs about 1 to 6 ns a row, and about 380 on Spark's row path (row 540) |

**Much of this has an owner already.** Rows 30, 103 and 577 (milestone 9) have the remainders, the
interval forms and the decimal remainders. Items 142 and 151 of `m10/SCOPE.md` have row 540's
decimals, `dt * i` (row 104) and `width_bucket` (row 344). This milestone takes over none of them,
only what they leave open when it starts.

Row 662 timed nine classes of operations on nanosecond timestamps, as loops written by hand over
Java arrays. The scalar loop beat the vector loop in none of them at 256 bits, in one at 512 and in
five at 128. Other types were not in it. So **where a vector form exists at 256 or 512 bits, this
milestone does not replace it**: there it adds what has no kernel.

## 3. What it does not do

- It raises no error. A batch on which Spark raises still goes to Spark, whose message is then right.
- It does not make a batch of results into rows any faster: rows 871 and 872 do.
- It does not touch strings, aggregates, joins, or code of one row (milestone 16).

## 4. Before its first row

1. **Count the rows that fall back.** The TPC-DS queries over cached tables, each cold and then
   warm, with the sums of Varka's own counters by reason. No run records that today. Case 2 is
   built only if that count, or a real workload, shows such batches.
2. **Read the trial of row 876** (milestone 11): one description of a node from which both the
   vector and the scalar code come. Without it each scalar form is one more hand-written version of
   a node, and case 1 is then kept to the few functions worth it.
3. **Time a loop that computes, over native memory.** `VarkaNanosFormBenchmark` ran at 512 bits on
   an EPYC 9V74 (run 53213522658 of `MaxGekk/spark`, branch `varka-batch9`; its results are on
   `varka-699t-scalar-cast-result`, not merged): a loop that only copies took 1.5 times as long as
   the vectors at 4,096 rows and 2.5 times at 512, though the same loop over Java arrays was as fast
   as they are. The loops of row 540 do compute over native memory, but they were written and timed
   by hand, at 128 bits for the figure above. No emitted kernel whose scalar loop computes has been
   timed.

## 5. Done when

1. Each of the 39 pairs has a kernel, or a line that says why it stays with Spark.
2. For each of the nine reasons of case 2 that the count of section 4 shows, the kernel computes the
   batch where Spark answers, or there is such a line. Where Spark raises, the batch still goes to
   Spark, and a test holds both kinds.
3. Each form refused at two long lanes is computed by a scalar loop that is not slower than Spark's
   row path, or has such a line.
4. No form is slower at 256 or 512 bits than before, by a before and after pair of benchmark runs on
   one CPU model. The never-slower gate cannot say so: it compares with Spark's row path.
5. Each scalar loop agrees with Spark and with `VarkaReference`, which stays written by hand.

## 6. Risks

- **The size of a method.** C2 compiles none above 8,000 bytes. A scalar loop gets a method of its
  own, never a branch in the vector body.
- **One more arm to test** for each option of the matrix. So a form is scalar or vector by a rule of
  the host and the shape, and no option is added without a reader.
- **One mistake in both forms**, if both come from one description. So the reference does not.
