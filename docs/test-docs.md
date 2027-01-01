# How the documentation is checked: examples that are run, benchmark tables and the built site

The documentation has four checks. The tutorial runs the `clojure`
code blocks of the pages listed in
[scripts/tutorial.mjs](https://github.com/day8/evacol/blob/main/scripts/tutorial.mjs)
and compares each printed result with the real one.
[The integration check](#live-pages) does the same for `re-frame2.md`
and the four pages `live-*.md`, whose examples need re-frame2. A third
check compares the tables of the
[DataScript comparison](datascript-benchmarks.md) with the results
that were recorded. The site check loads the built site in a browser,
where every internal link must reach a page and an anchor that exist,
and holds each page to a ceiling on its length.

CI runs the four on each push and pull request, beside the checks of
the library. [How EvaCol is tested](testing.md) has the table of the
checks, each with its command and what it needs.

## Documentation examples { #documentation-examples }

Every `clojure` code block on a checked page is run, and each value
written after [`;; =>`](start.md#reading-the-examples) is compared
with the value the code returns. A page that shows a wrong result
fails the check.

```sh
npm run tutorial
```

The command runs `scripts/tutorial.mjs`, which turns each page named
in its list into a ClojureScript namespace. It then compiles those
namespaces and runs them in Node.

* **Which fences run.** Only a fence tagged `clojure` that is written
  with three backticks at the left margin. A fence that is not run
  says so by its tag: `edn` for data, `text` for a figure, printed
  output or code that is not meant to run, `sh` or `powershell` for a
  command.
* **Each page is one session.** The `clojure` fences of a page are
  joined from top to bottom into one namespace, so a later block can
  use what an earlier one defined. A `(require '[…])` on a line of its
  own moves into the namespace declaration. A name defined on one page
  is not visible on another.
* **How a `;; =>` line is compared.** The line ends one example. The
  forms since the previous example in the same fence are evaluated in
  order, and the value of the last one is compared with the text after
  `;; =>`, read as quoted data. The comparison is ClojureScript `=`,
  so a set or a map matches whatever order it is printed in. The
  expected value has to fit on that one line.
* **Other forms run for their effect.** Forms with no `;; =>` after
  them in their fence, such as a closing `def`, are evaluated and not
  compared.

A passing example prints its page, line and value, and the run ends
with a `PASS` line that counts the examples and the pages. A mismatch
stops the run and reports the page, the line, the expected value and
the actual one. An example that throws is reported with its page and
line. The script also rejects an unclosed fence, a `;; =>` with no
expression or no expected value, and a listed page that has no
`;; =>` at all.

The script refuses, with the page and the line, what it would
otherwise skip without a word:

* **A fence of code that it would not read.** A `clojure` fence that
  is indented, as in a list item or a callout, that stands in a
  quotation or that is written with more than three backticks, and a
  fence whose tag is another spelling of Clojure, such as `clj` or
  `cljs`. A block of code that folds is written
  `<details markdown="1">` with its fences at the margin.
* **A fence that does not say what it is.** A fence with no tag or
  with a tag that is not among those above, and any fence written
  with `~~~`. A fence that is not run may be indented.
* **A value that it would not compare.** A value after `;; =>` in a
  fence that is not run, or outside every fence, as in an indented
  block or in `<pre>`. A comment in a fence that is run which holds
  `=>` and is not written `;; =>`. A form that begins with `(` at the
  left margin of an `edn` fence.
* **A page that nothing runs.** The pages that are in no list of
  pages that are run are held to the same rules, and such a page holds
  no fence of Clojure. The script's table of exceptions names
  `datascript-benchmarks.md`, `start.md` and `testing.md`, each with
  the number of such fences it holds and the reason that nothing runs
  them, and a page with another number fails. A page that is listed
  twice fails too.

The ten pages that build [the rules engine](rules.md) grow one engine
from page to page, and a name defined on one page is not visible on
another. A page that changes part of the engine therefore carries the
whole of it in a block that folds, headed "The engine so far", and
then defines again the functions that it changes, as a reader would at
a REPL.
[scripts/rules-steps.mjs](https://github.com/day8/evacol/blob/main/scripts/rules-steps.mjs)
lists the pages in order, and the command fails in three cases: a
folded block is not the engine as the page before leaves it, word for
word; an engine that a page shows whole is not that engine with the
page's own changes; or a page does not state the number of lines that
the engine has reached.

All the pages run in one Node process. A setting that is global to
the process, such as the [SIMD switch](simd.md#enabling), carries over
from one page to the pages that run after it.

The check establishes that the examples return the values shown, in a
development build under Node. It does not cover the fences of Clojure
that the script's table excuses, a fence tagged as not run, or code
outside a fence that shows no value after `;; =>`. Code that needs
re-frame2 cannot run here. The
[integration check](#live-pages) runs the pages on live queries and
compares the values they show in the same way. The check compares
values only. A statement in prose, a timing or a published benchmark figure
is compared with nothing. The benchmark tables have
[one narrower check](#benchmark-tables).

## The examples of the pages on live queries { #live-pages }

The pages of the group [re-frame2](re-frame2.md) need re-frame2, so
`npm run tutorial` cannot run their examples.
`npm run test:integration` runs them, after
[the checks of the integration](testing.md#re-frame2-integration) and
with the re-frame2 sources that those checks need.
[scripts/live-pages.mjs](https://github.com/day8/evacol/blob/main/scripts/live-pages.mjs)
reads the `cljs` code blocks of each page as the page tells a reader
to type them into
[the REPL of the integration project](testing.md#integration-repl).

* **The project's forms are compared and not run.** The `ns` form,
  each function and each registration that a page shows is compared
  with the form of the same name in
  [team.cljs](https://github.com/day8/evacol/blob/main/integration/src/example/team.cljs),
  or in
  [fanout.cljs](https://github.com/day8/evacol/blob/main/integration/src/example/fanout.cljs)
  for a registration that the first file does not have. A page may
  leave out comments, `^:private` and the docstring of `ns`. Any other
  difference fails the check. A `def` that the file also defines, such
  as `rules`, is compared in the same way, and is run as well, because
  a reader types it.
* **Every other form is run, in the order of the page.** A keyword
  written `::earners` is read as `::team/earners`. Each page is a
  namespace and a frame of its own, with the wrapped plain-atom
  adapter installed.
* **Each printed result is compared with the real one**, by the
  comparison that the tutorial uses. A set or a map is compared as a
  value, so the order in which its elements are printed is not
  checked.

A result that differs stops the run with the page, the line, the form
and the two values. A form that differs from the project's stops it
before anything is compiled, with the page's version and the file's
where they part. A run with no fault ends with `PASS` and the number
of examples.

Nothing else checks these pages, so the check refuses what it would
otherwise pass over without a word. Each of these stops it before
anything is compiled, with the page and the line:

* **A fence of code that it would not read.** It reads a fence that is
  written with three backticks at the left margin and tagged exactly
  `cljs`. A `cljs` fence that is indented or in a quotation is
  refused, and so is one whose tag holds `clj` or `clojure` and is
  anything but `cljs`, such as `clojure` or `cljs title="…"`. A fence
  that is not code of the page takes one of the tags of
  [a fence that is not run](#documentation-examples) and is not read.
  A fence with any other tag, or with none, is refused, and so is any
  fence written with `~~~`.
* **A value that it would not compare.** A value is written after
  `;; =>`. A comment in a fence of code that holds `=>` in any other
  form, such as `; =>`, is refused, and so is a value after `;; =>`
  in a fence that is not read or outside every fence.
* **A typed form that registers.** A form that is run is refused when
  it holds a symbol whose name begins `reg-`, under any alias and at
  any depth. It would put its handler in place of the project's for
  the rest of the run.

The check covers the five pages of its list, which is in
`scripts/lesson-check.mjs` beside what the two checks share. Like the
tutorial, it compares values only: a statement in prose or a timing is
compared with nothing.

## The benchmark tables against the recorded results { #benchmark-tables }

The tables of the [DataScript comparison](datascript-benchmarks.md)
are written by a script from the results of one recorded run. A check
fails when the page is out of step with those results.

```sh
npm run docs:datascript -- --check
```

The command runs
[bench/datascript/report.mjs](https://github.com/day8/evacol/blob/main/bench/datascript/report.mjs),
which builds the marked sections of the page and the data of the
interactive file from `results.csv` and `results.json` in
`bench/datascript/`. With `--check` it writes nothing. It fails, and
names the file that is stale, when the page or the interactive file
differs from what it would write. Without `--check` it rewrites the
two files, as
[How the published numbers are refreshed](datascript-benchmarks.md#refresh-the-published-numbers)
describes.

The check times nothing. It establishes that the published tables are
those of the recording, and nothing about the figures themselves.

## The built site { #site-check }

The site check drives Chromium through Playwright over the built
site. Like
[the browser checks of the library](testing.md#browser-checks), it
runs without network access and fails on a page error. It needs the
built site, and building it needs
[uv](https://docs.astral.sh/uv/getting-started/installation/) to run
the pinned version of Zensical.

```sh
npm run site
npx playwright install chromium
npm run test:site
```

[The site check](https://github.com/day8/evacol/blob/main/scripts/test-site.mjs)
serves the files in `out/site` under the path the site is published
at, without contacting the live site. It loads every page with its
icon and images, and requires every internal link to reach an existing
page and anchor. It works the editable queries and the index-order
selector, follows the redirects from retired URLs, opens the
playground and the benchmark explorer, steps through both animated
explainers, confirms that every page is in the sidebar and runs one
search. Among the queries it types into the lesson are one with a
section after `:where`, which must show its window beside the same
working of its clauses, and one in the scalar form, which must show
one value and count one row.

A click on a link inside the site swaps the content of the page
without loading a page, so a page reached by a click is checked as
well. The check goes from the home page to the lesson by the sidebar,
away and back, and works the lesson both times: its script has to
start again each time the page is swapped in. None of those clicks
may load a page, and a click on an animated explainer, which is a
page of its own outside the theme, must.

### A ceiling on the size of a page { #page-size }

Before it opens the browser, the site check measures every page, and a
page of more than 300 lines, or of more than six sections that begin
`##`, fails it with the page, the count and the ceiling, because a
page that long should become two. A block that folds, written
`<details>`, is not counted: it holds what a reader opens to run the
page, such as the code of the page before, and not what the page
explains. A block that is opened and never closed fails the check,
because nothing after it would be counted. A page that is looked up and not
read through, such as a reference, has no ceiling. A page that is over
the ceiling and not yet divided is held to the number in the table,
for the lines or the sections that it is over. Both kinds are listed,
each with its reason, in the one table of
[scripts/page-size.mjs](https://github.com/day8/evacol/blob/main/scripts/page-size.mjs).
`node scripts/page-size.mjs` prints the size of every page and, beside
each page of the table, what that page is held to.
