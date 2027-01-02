// The ceiling on the size of a page of the docs. `npm run test:site` fails on
// what `oversize` returns, and `node scripts/page-size.mjs` prints the size
// of every page beside the ceiling it is held to.
//
// A page that is read through holds few ideas, so it has at most 300 lines
// and six sections, a section being a heading of the second level. A page
// past either number should become two pages. An exception is one line of
// the table below and nothing else, so that a reviewer sees every number
// that is raised.
import { readdir, readFile } from 'node:fs/promises'
import { fileURLToPath } from 'node:url'
import { fenceLines } from './lesson-check.mjs'

export const ceiling = { lines: 300, sections: 6 }

const none = Infinity
// In an entry: the ceiling of every page, for a measure the page is not over.
const std = null
const over = 'over the ceiling and not yet divided'

// [page, lines, sections, reason]. A name that begins with * stands for
// every page whose name ends as it does.
//
// An entry with no ceiling is for a page in which a reader looks one thing
// up and does not read from the top. An entry with a number is for a page
// that is over the ceiling and not yet divided. It gives a number of its own
// for each measure the page is over, and the page is held to that number.
// The other measure is written `std` and keeps the ceiling of every page.
// The entry goes once the page is within the ceiling.
export const exceptions = [
  ['*-reference.md', none, none, 'the reference of a group: an entry for each form, rule, limit and message, looked up by name'],
  ['queries.md', none, none, 'the reference of the group Queries, kept at the address that other pages link to'],
  ['live-cost.md', none, none, 'the reference of the group on live queries: rules, limits, counters and messages'],
  ['api.md', none, none, 'an entry for each public function, looked up by name'],
  ['datascript.md', none, none, 'a list of the differences from DataScript, looked up by the form being ported'],
  ['test-library.md', none, none, 'the catalogue of the tests: an entry for each subject, looked up by the subject or by the test file'],
  ['datascript-benchmarks.md', none, none, 'the record of the DataScript comparison: a table and its conditions for each benchmark'],
  ['measurements.md', none, none, 'a record of measured costs: a section for each measurement'],
  ['reverse-indexes.md', none, none, 'the record of one benchmark run and the advice drawn from it: when an index is worth adding, then a table for each query, the load and the memory'],
  ['eav.md', 362, 8, over + '; the first lesson, with an interactive example in each section, and nobody is dividing it yet'],
]

const table = 'the table in scripts/page-size.mjs'
const entryFor = name => exceptions.find(([page]) =>
  page.startsWith('*') ? name.endsWith(page.slice(1)) : name === page)

// The lines of a page and its headings of the second level. A line inside a
// code fence is a line and is never a heading. A block that folds, from the
// line that begins <details to the line that begins </details>, is not
// counted: it holds what a reader may pass over, such as the answer to a side
// question, and not what the page sets out to explain. A line that opens a
// block and closes it folds nothing, and `folded` says that the page ends
// inside a block, so that the rest of it was not counted.
export function size(markdown) {
  let lines = 0, sections = 0, folded = false
  for (const { line, place } of fenceLines(markdown.replace(/\r?\n$/, ''))) {
    if (place === 'unclosed') break
    const text = place === 'outside' ? line : ''
    if (text.startsWith('<details') && !text.includes('</details>')) folded = true
    if (!folded) {
      lines++
      if (text.startsWith('## ')) sections++
    }
    if (text.startsWith('</details>')) folded = false
  }
  return { lines, sections, folded }
}

// Every page in docs/ or in a folder below it, by its path from docs/.
export async function sizes(dir = new URL('../docs/', import.meta.url)) {
  const names = (await readdir(dir, { recursive: true }))
    .map(name => name.replaceAll('\\', '/')).filter(name => name.endsWith('.md')).sort()
  return Promise.all(names.map(async name =>
    ({ name, ...size(await readFile(new URL(name, dir), 'utf8')) })))
}

// One message for each page that is past its ceiling, and for each entry of
// the table that its page no longer needs.
export function oversize(pages) {
  const faults = []
  const count = (n, word) => `${n} ${word}${n === 1 ? '' : 's'}`
  const words = { lines: n => count(n, 'line'), sections: n => `${count(n, 'section')} (headings that begin ##)` }
  const limits = `${ceiling.lines} lines and ${ceiling.sections} sections`
  for (const page of pages) {
    const { name } = page
    const entry = entryFor(name)
    const own = { lines: entry?.[1] ?? std, sections: entry?.[2] ?? std }
    const numbered = entry && (Number.isFinite(own.lines) || Number.isFinite(own.sections))
    const past = [], held = [], spare = []
    if (page.folded) faults.push(`docs/${name} opens a block with <details and never closes it, so the page was not measured from there on.\n  Close the block with </details> at the start of a line.`)
    for (const measure of ['lines', 'sections']) {
      const most = own[measure] ?? ceiling[measure]
      if (page[measure] > most) {
        past.push(`${words[measure](page[measure])}, and ${own[measure] === std ? 'the' : 'its'} ceiling is ${most}`)
        if (own[measure] !== std) held.push(measure)
      } else if (Number.isFinite(own[measure]) && page[measure] <= ceiling[measure]) spare.push(measure)
    }
    if (past.length) {
      faults.push(`docs/${name} has ${past.join('; and ')}.\n` + (held.length
        ? `  The page is over the ceiling of ${limits} and is not yet divided, so ${table} holds it to the number there.\n  Divide the page, or move the addition to a page of its own.`
        : `  A page past the ceiling should become two pages, each with few ideas.\n  An exception goes in ${table} and nowhere else: one line, with its reason.`))
    } else if (numbered && page.lines <= ceiling.lines && page.sections <= ceiling.sections) {
      faults.push(`docs/${name} has ${count(page.lines, 'line')} and ${count(page.sections, 'section')}, which is within the ceiling of ${limits}.\n  Remove its entry from ${table}, so that the page is held to the ceiling of every page.`)
    } else {
      for (const measure of spare) {
        faults.push(`docs/${name} has ${words[measure](page[measure])}, which is within the ceiling of ${ceiling[measure]}, and its entry in ${table} gives it ${own[measure]}.\n  An entry gives a page a number of its own only for the measure it is over. Write \`std\` for the ${measure}.`)
      }
    }
  }
  for (const [page] of exceptions) {
    if (!page.startsWith('*') && !pages.some(({ name }) => name === page)) {
      faults.push(`${table[0].toUpperCase() + table.slice(1)} names ${page}, and docs/ has no such page.\n  Remove the entry.`)
    }
  }
  return faults
}

if (process.argv[1] === fileURLToPath(import.meta.url)) {
  const pages = await sizes()
  for (const { name, lines, sections } of pages) {
    const entry = entryFor(name)
    const held = !entry ? '' : entry[1] === none ? '  no ceiling'
      : `  held to ${entry[1] ?? ceiling.lines} lines and ${entry[2] ?? ceiling.sections} sections`
    const mark = lines > ceiling.lines || sections > ceiling.sections ? '*' : ' '
    console.log(`${mark} ${name.padEnd(28)} ${String(lines).padStart(5)} lines ${String(sections).padStart(3)} sections${held}`)
  }
  console.log(`\n* marks a page over the ceiling of ${ceiling.lines} lines and ${ceiling.sections} sections. The table in this script gives each such page no ceiling or a number of its own.`)
  const faults = oversize(pages)
  if (faults.length) {
    console.error('\n' + faults.join('\n\n'))
    process.exit(1)
  }
}
