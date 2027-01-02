# EvaCol Rules: a rules engine built on EvaCol

A rules engine in ClojureScript, built as a layer over EvaCol's
[differential dataflow](differential.md):

<https://day8.github.io/evacol-rules/>

Notes:

* Same intent as [Clara](https://www.clara-rules.org/) and
  [O'Doyle Rules](https://github.com/oakes/odoyle-rules), but they use
  the Rete algorithm, not differential dataflow.
* About 500 lines of code, leveraging EvaCol.
* Already fairly fully featured as a rules engine. See its
  [issues](https://github.com/day8/evacol-rules/issues) for possible
  future work.
* Independent of re-frame, yet clearly shaped by its potential future
  needs.

Performance: I've
[benchmarked](https://day8.github.io/evacol-rules/benchmarks/) the
Rete solutions, and the faster of them, Clara Rules, is about 3x
faster than this differential dataflow solution. But it might be fast
enough for a lot of use cases, and it has the advantage that it works
hand-in-glove with an EAV datastore.
