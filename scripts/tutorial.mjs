import { mkdir, readdir, readFile, writeFile } from 'node:fs/promises'
import { checkSource, clojureFences, fences, livePages, marker } from './lesson-check.mjs'

const root = new URL('../', import.meta.url)
const dir = new URL('out/tutorial-src/lesson/', root)
const pages = ['eav', 'values', 'transactions', 'transaction-report',
  'new-entities', 'lookup-refs', 'saving', 'transaction-reference',
  'pull', 'pull-references', 'pull-recursion', 'pull-many', 'pull-reference',
  'query-patterns', 'query-inputs', 'query-predicates', 'aggregates',
  'aggregate-functions',
  'query-absence', 'query-or', 'query-rules', 'query-forms', 'query-pull',
  'query-order', 'queries',
  'storage', 'blocks', 'ea', 'indexes',
  'execution', 'execution-paths', 'execution-scans', 'execution-counts',
  'execution-shortcuts', 'execution-results', 'simd', 'execution-reference',
  'views', 'view-transactions', 'view-composition', 'view-forms', 'view-pull',
  'view-windows', 'view-reference',
  'differential', 'maintain-cancellation', 'maintain-joins',
  'maintain-clauses', 'maintain-sources', 'maintain-aggregates',
  'maintain-closure', 'maintain-pull', 'maintain-windows', 'explain',
  'derive', 'recursion', 'rules', 'rules-acting',
  'datascript',
].map(name => `docs/${name}.md`)
// A page that holds a fence of Clojure and is in neither list of pages
// that are run, with the reason that nothing runs it. A page with such a
// fence that is in no list and not here fails the check.
const notRun = {
  'datascript-benchmarks': 'its examples call DataScript, which the build of the tutorial does not have',
  'start': 'its one example shows how a result is written, with a database that the page does not define, and the page says that it is not run',
  'testing': 'its one fence is typed at the REPL of the integration project, to load that project, and shows no value',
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

const lessons = []
let total = 0
for (const file of pages) {
  const name = file.split('/').pop().slice(0, -3).toLowerCase()
  let source, checks
  try {
    ({ source, checks } = lesson(file, name, await readFile(new URL(file, root), 'utf8')))
  } catch (error) {
    // What was refused before the page could not be read is still reported.
    if (faults.length) console.error(faults.join('\n\n') + '\n')
    throw error
  }
  await emit(name, source)
  lessons.push(`[lesson.${name}]`)
  total += checks
}

// A page that no script runs must hold no fence of Clojure, or be in the
// table above with its reason.
const run = new Set([...pages, ...livePages.map(name => `docs/${name}.md`)])
const table = 'the table `notRun` of scripts/tutorial.mjs'
const docs = (await readdir(new URL('docs/', root))).filter(name => name.endsWith('.md')).sort()
for (const name of docs) {
  const file = `docs/${name}`
  const reason = notRun[name.slice(0, -3)]
  if (run.has(file)) {
    if (reason) faults.push(`${file} is run, and ${table} names it.\n  Remove the entry.`)
    continue
  }
  const lines = clojureFences(await readFile(new URL(file, root), 'utf8'))
  if (lines.length && !reason) {
    faults.push(`${file}:${lines[0]} opens a fence of Clojure${lines.length > 1 ? `, the first of ${lines.length} on the page` : ''}, and nothing runs the page.\n  The page is not in the list of scripts/tutorial.mjs or in the list of the pages on live queries in scripts/lesson-check.mjs.\n  Add it to a list so that its examples are run, tag the fence \`edn\` if it holds data alone, or add the page to ${table} with the reason.`)
  }
  if (reason && !lines.length) {
    faults.push(`${file} holds no fence of Clojure, and ${table} names it.\n  Remove the entry.`)
  }
}
for (const name of Object.keys(notRun)) {
  if (!docs.includes(`${name}.md`)) {
    faults.push(`${table[0].toUpperCase() + table.slice(1)} names ${name}, and docs/ has no such page.\n  Remove the entry.`)
  }
}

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
console.log(`${pages.length} pages are run, ${skipped} fences on them are marked as not run, and ${Object.keys(notRun).length} pages with a fence of Clojure are not run, each for a stated reason`)
