# Scanning Parquet pages with vectors: results

How far should decoding be fused with the kernel in `SELECT sum(price * qty) WHERE city = 'Paris'`,
where `city` is dictionary codes packed in `w` bits? And what does decompression cost?
`sql/varka/plans/m12/PLAN.md` uses the answers. The programs come in a pull request of their own.

| file | what it times |
| :--- | :--- |
| `results/levels.txt` | no nulls: `base`, a scalar loop; `L1`, codes, then values, then a kernel; `L2`, codes, then a kernel on codes; `L3`, one loop from packed codes to the sum. Four widths, 65,536 and 4,194,304 rows |
| `results/hard.txt` | nulls and repeated runs at 13 bits: the same arms; `BIT`, hits to a bitmap of rows, then a sum; `L3x`, `L3` with `IntVector.expand` for nulls in place of `Long.expand` |
| `results/codec.txt` | what Snappy, Zstd and LZ4 take to decompress a row, native code through pyarrow |
| `results/codecs-java-native.txt` | the native libraries Spark ships against `aircompressor`, plain Java |
| `results/own-decoders.txt` | our own Snappy and LZ4 decoders in Java against the native libraries |
| `results/levels-mix.txt` | one kernel for every width against a kernel that saw one; a laptop |
| `results/float-pushdown.txt` | no times: what parquet-java 1.18.1 prunes for `0.0`, `-0.0` and NaN |
| `results/negzero-pushdown.txt` | no times: rows of `-0.0` that Spark 4.3.0 loses for `d = 0.0`, v1 and v2 |
| `results/write-statistics.txt` | no times: the bounds, counts and column index that parquet-java 1.18.1 writes for NaN, zeros, nulls and long strings, and what its public page writers leave out |
| `results/snappy-literals.txt` | no times: into how many pieces Snappy cuts a page that does not shrink |

Every file but the last comes from GitHub's runners, where one test ran at a time, three starts of
each. Every program compares its answer with a plain computation.

`hard.txt`, 65,536 rows, no nulls and 10% nulls, ns a row, medians:

| CPU, bits | `L1` | `L2` | `L3x` | `L1`, nulls | `L2`, nulls | `L3x`, nulls |
| :--- | :--- | :--- | :--- | :--- | :--- | :--- |
| EPYC 7763, 256 | 1.26 | 0.64 | 0.72 | 1.56 | 0.93 | 1.03 |
| EPYC 9V45, 256 | 0.77 | 0.45 | 0.36 | 0.90 | 0.59 | 0.47 |
| EPYC 9V45, 512 | 0.63 | 0.26 | 0.21 | 0.67 | 0.30 | 0.24 |
| EPYC 9V74, 256 | 1.12 | 0.58 | 0.56 | 1.34 | 0.84 | 0.73 |
| EPYC 9V74, 512 | 0.96 | 0.39 | 0.36 | 1.04 | 0.47 | 0.39 |
| Intel Xeon 6975P-C, 256 | 0.91 | 0.57 | 0.58 | 1.09 | 0.81 | 0.76 |
| Intel Xeon 6975P-C, 512 | 0.56 | 0.26 | 0.24 | 0.62 | 0.36 | 0.28 |
| Neoverse-N2, 128 | 2.74 | 2.37 | 2.24 | 4.77 | 4.53 | 3.35 |

**What to know before using them**

- Keep `L3x` and not `L3`: with nulls `Long.expand` was compiled as plain Java and is several times
  slower.
- A first run timed 4 million rows with 24 passes. `L3` had not settled, and its times jumped by
  two between starts. These files use 120.
- **Not measured:** disk, real files, run headers, reading null levels. The columns that are summed
  are plain and have no nulls. The data is generated.
