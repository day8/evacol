# The browser playground: what each panel shows

The playground is a web page that runs EvaCol in a browser tab. It
holds six employees in one database with two
[materialised views](views.md), applies a fixed set of edits to them,
and shows what each edit did: the
[signed changes](differential.md#signed-changes) to the facts, the
change to the view, the number of changes that left each step of the
view's query, and the history of database values.

It is hosted at
[day8.github.io/evacol/try/](https://day8.github.io/evacol/try/)
and needs nothing installed. The database lives in the tab, so
reloading the page starts again from the original six employees. The
page can also be [built as a single file](#run-the-playground-offline)
and opened without a network.

## The data and the two views { #the-data-and-the-two-views }

The database holds the three employees used across this guide and
three more. The page labels the `:dept` attribute “Team”.

| ID | Name | Team | Salary | Office |
| ---: | --- | --- | ---: | --- |
| 101 | Maya | Engineering | $120,000 | Sydney |
| 102 | Bob | Engineering | $95,000 | Sydney |
| 103 | Nora | Sales | $105,000 | Perth |
| 104 | Eli | Engineering | $85,000 | Singapore |
| 105 | Zoe | Engineering | $115,000 | Sydney |
| 106 | Owen | Sales | $90,000 | Perth |

Two views are registered on it. `:seniors` lists the engineers who
earn at least $100,000, and `:office-counts` counts the employees in
each office.

```edn
;; :seniors: each engineer who earns at least $100,000.
[:find ?e ?name
 :where
 [?e :dept :engineering]
 [?e :salary ?s]
 [(>= ?s 100000)]
 [?e :name ?name]]

;; :office-counts: each office with the number of its employees.
[:find ?city (count ?e) :where [?e :office ?city]]
```

The playground's query names the salary `?s` where the other pages use
`?pay`. At the start `:seniors` holds Maya and Zoe.

## The panels and controls { #panels }

Every edit is one transaction applied with `d/with` to the selected
database. The page keeps each database value it has produced and
numbers them **DB 0**, **DB 1** and so on, in the order they were
made. The panels always describe the selected database and the edit
that produced it.

| Name on the page | Kind | What it shows or does |
| --- | --- | --- |
| **Employees** | Panel | The name, team and salary of each employee in the selected database, with that database's number. Selecting a name chooses the employee that the edit buttons apply to. Bob is selected at the start. |
| **+$10k**, **−$10k** | Buttons | Raise or lower the selected employee's salary by $10,000. |
| **To Sales**, **To Engineering** | Button | Moves the selected employee to the other team. The label names the destination. |
| **Changes** | Panel | The signed changes of the edit. Under each changed attribute it lists the fact removed, with −1, and the fact added, with +1. Under `:seniors` it lists the rows that entered or left the view, or **No rows changed**. A sentence below states why the view did or did not change. At DB 0, where there is no edit, it shows whether the selected employee meets each of the query's two tests. |
| **Senior engineers** | Panel | The rows of `:seniors` in the selected database and their number. **Added** marks a row that the edit added. Below the rows, **Same result object** or **New result object** reports whether this database's result is `identical?` to its parent's. |
| **Database history** | Panel | One node for each database value, labelled with its number and the edit that made it and joined by a line to its parent. Selecting a node selects that database. An edit made from an older node starts a new branch beside the existing one. |
| **Undo** | Button | Selects the parent of the selected database. The database it leaves remains in the history. |
| **Verify result** | Button | Runs the query with `d/q` on the selected database and reports whether the result equals the view. |
| **View query** | Button | Opens a dialog with the `:seniors` query and, for the selected database, **Changes leaving each clause**: four numbers labelled Team, Salary, Threshold and Name. |
| **Reset** | Button | Returns to the original database and discards the history. |

**Same result object** and **Verify result** test different things.
The first compares two results by [identity](view-transactions.md#result-identity).
The second compares the view with a fresh query by value, which holds
after every edit.

## The three canonical edits { #canonical-edits }

Three edits to Bob, made in order from the original database, produce
the three outcomes a salary or team change can have for `:seniors`:
a row enters, nothing changes, a row leaves.

| Edit to Bob | Databases | Team | Salary | Threshold | Name | Senior engineers |
| --- | --- | ---: | ---: | ---: | ---: | --- |
| **+$10k**, to $105,000 | DB 0 → DB 1 | 0 | 2 | 1 | 1 | Bob is added. New result object. |
| **+$10k**, to $115,000 | DB 1 → DB 2 | 0 | 2 | 0 | 0 | No change. Same result object. |
| **To Sales** | DB 2 → DB 3 | 1 | 1 | 1 | 1 | Bob is removed. New result object. |

The four numbers are the view's
[`:stage-deltas`](differential.md#stage-deltas), one for the step of
each clause, and
[a zero among them](explain.md#reading-the-counts) does not mean that
the step did no work. Each raise sends two changes out of the Salary
step, the old salary with −1 and the new one with +1. On the second
raise both $105,000 and $115,000 pass the threshold, and once the
Threshold step has dropped the salary the two changes for Bob cancel,
so that step counts 0 and the Name step receives nothing.

Because every database value is kept, an edit made from an earlier
node does not disturb the databases that came after it. A transfer
made at DB 0 after the three edits above becomes DB 4, a second child
of DB 0, and DB 1 to DB 3 remain as they were.

## The string-column explorer { #string-columns }

The **String columns** section, below the history, displays one block
of a string attribute as EvaCol stores it and runs a
[prefix search](execution-scans.md#dictionary-scans) against it. It reads
the same selected database as the panels above.

| Name on the page | What it shows or does |
| --- | --- |
| **Office**, **Name** | Choose the attribute whose block is displayed, `:office` or `:name`. |
| **Starts with** | The prefix to search for. It begins as `S` for offices and `B` for names. The search is case-sensitive, and an empty prefix matches everyone. |
| **Dictionary** or **Direct strings** | The kind of [string column](block-values.md#string-columns) the block uses: a dictionary for `:office`, which has three distinct strings in six rows, and direct strings for `:name`, which has six. |
| **1 · Test each office once**, **1 · Test each name once** | The distinct strings held by the block, with those that begin with the prefix highlighted. An office shows its code and the number of people there, read from the `:office-counts` view. A name shows its position. |
| **2 · Follow the matching codes**, **2 · Use matching positions** | One card for each row of the block, giving the employee's ID and name with the code or position stored for that row. The highlighted rows are the result of a fresh `d/q` for the prefix. |
| The summary | The number of matching employees, and the column's size as [typed bytes](blocks.md#measuring) and string slots: 6 and 3 for `:office`, 0 and 6 for `:name`. |
| **Move Bob to Perth**, **Move Bob to Sydney** | Changes Bob's office in one transaction. Shown for **Office** only. |
| **Undo** | The same action as **Undo** in **Database history**. Shown for **Office** only. |
| **See the query and memory accounting** | The search query and the query of `:office-counts`. |

**Move Bob to Perth** lowers the Sydney count from 3 to 2 and raises
the Perth count from 2 to 3. The `:seniors` query reads no `:office`
fact, so the edit does
[not advance that view](maintain-sources.md#views-on-views), and
**View query** shows no numbers for the resulting database.

The display reads the block with
[`d/string-block`](block-values.md#string-columns). The source is in
[`core.cljs`](https://github.com/day8/evacol/blob/main/demo/src/playground/core.cljs)
and
[`columns.cljs`](https://github.com/day8/evacol/blob/main/demo/src/playground/columns.cljs).

## Running the playground offline { #run-the-playground-offline }

The playground builds into one HTML file that contains the page, its
stylesheet and its compiled script, which includes the database
engine. After the [local setup](start.md#run-the-examples),
`npm run build` writes the file to `out/evacol.html`, and
it opens directly from disk.

For work on the playground itself, `npm run demo` starts a build that
recompiles on every change and serves the page at
[localhost:8097](http://localhost:8097/).
