* task: VARKA-678 (7.1 #8)
* added: 2026-12-28
* predicted: the four zone suites add under 30, 60, 20 and 20 s to a Build's catalyst bin, on four
  cores
* measured: 2581, 10840, 1916 and 1085 ms of suite time in the Build of #2520, a JVM's start not
  counted
* ratio: 0.05 to 0.18 of the bound
* note: estimates were upper bounds for four cores, with no doubling
