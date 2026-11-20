# VARKA-262: reproducers of disagreements between Varka off and on, shrunk.
# status: regression (must agree) or known <row> (must still differ). The varka-386-* file is a regression since the apache/spark sync that brought SPARK-60315 (VARKA-386.md 2.1). The varka-387-* file is a regression (VARKA-387).
# The varka-619-* file is a regression (VARKA-619): IS NOT NULL over a narrow column in an int disjunct of a long-lane filter, which failed to emit, found when the Spark-level fuzzer first drew the narrow and boolean columns (row 352).
# A pivot row is replayed through the current fixture (VarkaSparkFuzz.fixtureRows), so it carries every VALUES column of it: the files written before the narrow and boolean columns (VARKA-352) carry them as typed NULLs, which no stored query reads.
