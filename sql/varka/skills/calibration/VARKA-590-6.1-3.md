* task: VARKA-590 (6.1 #3)
* added: 2027-01-01
* predicted: the merge with master adds under 30 s to a job
* measured: 0.15 to 2.51 s over the 18 jobs of one Build
* ratio: under 0.1
* note: pessimistic; the longest is the one job that also checks the generated files
