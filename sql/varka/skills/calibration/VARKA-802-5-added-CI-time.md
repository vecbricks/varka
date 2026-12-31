* task: VARKA-802 (5, added CI time)
* added: 2027-01-01
* predicted: the self-tests of the checker and of the merge script add under 30 s together to the
  house rules' step
* measured: 19 s: 52 s before both, 60 s with the first, 71 s with both
* ratio: under 0.63
* note: one run of each head on a GitHub runner; other rules may have merged between them
