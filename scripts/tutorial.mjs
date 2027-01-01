import { mkdir, readdir, readFile, writeFile } from 'node:fs/promises'
import { checkSource, fences, livePages, marker } from './lesson-check.mjs'
import { checkSteps, steps } from './rules-steps.mjs'

const root = new URL('../', import.meta.url)
const dir = new URL('out/tutorial-src/lesson/', root)
const pages = ['eav', 'values', 'transactions', 'transaction-report',
  'new-entities', 'lookup-refs', 'saving', 'transaction-reference',
  'pull', 'pull-references', 'pull-recursion', 'pull-many', 'pull-reference',
  'query-patterns', 'query-inputs', 'query-predicates', 'aggregates',
  'aggregate-functions',
  'query-absence', 'query-or', 'query-rules', 'query-forms', 'query-pull',
  'query-order', 'queries',
  'storage', 'ea', 'indexes',
  'blocks', 'block-values', 'block-updates', 'block-reuse',
  'execution', 'execution-paths', 'execution-scans', 'execution-counts',
  'execution-shortcuts', 'execution-results', 'simd', 'execution-reference',
  'views', 'view-transactions', 'view-composition', 'view-forms', 'view-pull',
  'view-windows', 'view-reference',
  'differential', 'maintain-cancellation', 'maintain-joins',
  'maintain-clauses', 'maintain-sources', 'maintain-aggregates',
  'maintain-closure', 'maintain-pull', 'maintain-windows', 'explain',
  'derive', 'recursion', ...steps,
  'datascript',
].map(name => `docs/${name}.md`)
// A page that holds fences of Clojure and is in neither list of pages that
// are run: how many such fences it holds, and the reason that nothing runs
// them. A page with such a fence that is in no list and not here fails the
// check, and so does a page here that holds another number of them, so a
// new example on one of these pages is seen.
const notRun = {
  'datascript-benchmarks': [5, 'its examples call DataScript, which the build of the tutorial does not have'],
  'start': [1, 'its one example shows how a result is written, with a database that the page does not define, and the page says that it is not run'],
  'testing': [1, 'its one fence is typed at the REPL of the integration project, to load that project, and shows no value'],
}
// A namespace with a hyphen in its name is read from a file with an underscore.
const emit = (name, source) =>
  writeFile(new URL(name.replaceAll('-', '_') + '.cljs', dir), source)

// What the check would otherwise pass over without a word, each with its
// page and line.
const faults = []
let skipped = 0

// Each page is one REPL session. Let the ClojureScript reader handle whole
// groups of forms. The last form before a result marker supplies its value.
function lesson(file, name, markdown) {
  const imports = new Set(['[lesson.check :as check]'])
  const body = []
  let checks = 0
  for (const fence of fences(file, markdown, 'clojure', faults)) {
    if (!fence.run) {
      skipped++
      continue
    }
    let forms = []
    for (const [offset, line] of fence.code.entries()) {
      const at = `${file}:${fence.first + 2 + offset}`
      const dep = line.match(/^\(require\s+'(\[[^\[\]]+\])\)\s*$/)
      if (dep) {
        imports.add(dep[1])
        continue
      }
      const result = line.match(marker)
      forms.push(result ? result[1] : line)
      if (!result) continue
      const expected = result[2].trim()
      if (!expected || !forms.some(s => s.trim() && !s.trim().startsWith(';'))) {
        throw new Error(`${at} needs an expression and a one-line expected value`)
      }
      body.push(`(check/expect! "${at}" '${expected}`, '  (fn []', ...forms, '  ))')
      forms = []
      checks++
    }
    body.push(...forms)
  }
  if (!checks) throw new Error(`${file} has no ;; => examples`)
  return {
    checks,
    source: `(ns lesson.${name}\n  (:require ${[...imports].join('\n            ')}))\n\n${body.join('\n')}\n`
  }
}

await mkdir(dir, { recursive: true })
await emit('check', checkSource)

// A page is read with what was refused before it still reported, should the
// page itself not be readable.
const reading = read => {
  try {
    return read()
  } catch (error) {
    if (faults.length) console.error(faults.join('\n\n') + '\n')
    throw error
  }
}

// A page is run once, by one script.
const listed = [...pages, ...livePages.map(name => `docs/${name}.md`)]
for (const file of new Set(listed.filter((file, at) => listed.indexOf(file) !== at))) {
  faults.push(`${file} is listed twice, in scripts/tutorial.mjs or in the list of the pages on live queries in scripts/lesson-check.mjs.\n  Remove one entry.`)
}

const lessons = []
let total = 0
for (const file of new Set(pages)) {
  const name = file.split('/').pop().slice(0, -3).toLowerCase()
  const markdown = await readFile(new URL(file, root), 'utf8')
  const { source, checks } = reading(() => lesson(file, name, markdown))
  await emit(name, source)
  lessons.push(`[lesson.${name}]`)
  total += checks
}

// A page that no script runs, in docs/ or in a folder below it, is held to
// the rules for a fence that is not run, and it holds no fence of Clojure,
// or as many as the table above excuses.
const run = new Set(listed)
const table = 'the table `notRun` of scripts/tutorial.mjs'
const count = n => `${n} fence${n === 1 ? '' : 's'} of Clojure`
const docs = (await readdir(new URL('docs/', root), { recursive: true }))
  .map(name => name.replaceAll('\\', '/')).filter(name => name.endsWith('.md')).sort()
for (const name of docs) {
  const file = `docs/${name}`
  const excused = Object.hasOwn(notRun, name.slice(0, -3)) ? notRun[name.slice(0, -3)][0] : null
  if (run.has(file)) {
    if (excused !== null) faults.push(`${file} is run, and ${table} names it.\n  Remove the entry.`)
    continue
  }
  const markdown = await readFile(new URL(file, root), 'utf8')
  const clojure = reading(() => fences(file, markdown, null, faults)).filter(fence => fence.clojure)
  if (clojure.length && excused === null) {
    faults.push(`${file}:${clojure[0].first + 1} opens a fence of Clojure${clojure.length > 1 ? `, the first of ${clojure.length} on the page` : ''}, and nothing runs the page.\n  The page is not in the list of scripts/tutorial.mjs or in the list of the pages on live queries in scripts/lesson-check.mjs.\n  Add it to a list so that its examples are run, tag the fence \`edn\` if it holds data alone, or add the page to ${table} with the number of such fences and the reason.`)
  } else if (excused !== null && !clojure.length) {
    faults.push(`${file} holds no fence of Clojure, and ${table} names it.\n  Remove the entry.`)
  } else if (excused !== null && clojure.length !== excused) {
    faults.push(`${file} holds ${count(clojure.length)}, and ${table} excuses ${excused}.\n  Put the new example on a page that is run, or change the number in the table, with a reason that is true of every fence.`)
  }
}
for (const name of Object.keys(notRun)) {
  if (!docs.includes(`${name}.md`)) {
    faults.push(`${table[0].toUpperCase() + table.slice(1)} names ${name}, and docs/ has no such page.\n  Remove the entry.`)
  }
}

// The pages of the rules engine build one engine, each from the one before.
const engine = await checkSteps(name => readFile(new URL(`docs/${name}.md`, root), 'utf8'), faults)

if (faults.length) {
  console.error(faults.join('\n\n'))
  console.error(`\nFAIL the pages are not as the tutorial requires in ${faults.length} place${faults.length === 1 ? '' : 's'}`)
  process.exit(1)
}

await emit('runner', `(ns lesson.runner
  (:require ${lessons.join('\n            ')}))

(defn main []
  (println "PASS ${total} tutorial examples across ${pages.length} pages"))
`)
const excused = Object.values(notRun).reduce((sum, [fences]) => sum + fences, 0)
console.log(`${pages.length} pages are run, ${skipped} fences on them are marked as not run, and ${count(excused)} on ${Object.keys(notRun).length} other pages are not run, each page for a stated reason`)
console.log(`The rules engine grows over ${engine.length} pages, each from the engine of the page before: ${engine.map(([, lines]) => lines).join(', ')} lines`)
