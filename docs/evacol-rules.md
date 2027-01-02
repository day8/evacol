# EvaCol Rules: a rules engine built on EvaCol

[**EvaCol Rules**](https://day8.github.io/evacol-rules/) is a small
rules engine for ClojureScript, with the same intent as
[Clara](https://www.clara-rules.org/) and
[O'Doyle Rules](https://github.com/oakes/odoyle-rules).

Facts are stored in an EAV datastore provided by the underlying
library, EvaCol. Rules are built up from Datalog queries across those
facts, and they are triggered using
[differential dataflow](differential.md) instead of the traditional
Rete algorithm.

**Performance:** I've
[benchmarked](https://day8.github.io/evacol-rules/benchmarks/) Clara
(Rete) to be, say, ~3x faster than this differential dataflow
solution. But EvaCol Rules is likely fast enough for most use cases,
and it has the considerable advantage of working hand-in-glove with an
EAV datastore.
