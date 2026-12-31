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

export const ceiling = { lines: 300, sections: 6 }

const none = Infinity
const over = 'was over the ceiling on 2026-12-31, when the check was added, and is held to its size on that day'
const divided = over + '; an open pull request divides it, which lowers or removes this entry'

// [page, lines, sections, reason]. A name that begins with * stands for
// every page whose name ends as it does.
//
// An entry with no ceiling is for a page in which a reader looks one thing
// up and does not read from the top. An entry with numbers is for a page
// that was already over when the check was added: it may shrink and may not
// grow, and its entry goes once the page is within the ceiling.
export const exceptions = [
  ['*-reference.md', none, none, 'the reference of a group: an entry for each form, rule, limit and message, looked up by name'],
  ['queries.md', none, none, 'the reference of the group Queries, kept at the address that other pages link to'],
  ['live-cost.md', none, none, 'the reference of the group on live queries: rules, limits, counters and messages'],
  ['api.md', none, none, 'an entry for each public function, looked up by name'],
  ['datascript.md', none, none, 'a list of the differences from DataScript, looked up by the form being ported'],
  ['datascript-benchmarks.md', none, none, 'the record of the DataScript comparison: a table and its conditions for each benchmark'],
  ['measurements.md', none, none, 'a record of measured costs: a section for each measurement'],
  ['reverse-indexes.md', none, none, 'the record of one benchmark run: a table for each query, the load and the memory'],
  ['blocks.md', 575, 7, divided],
  ['indexes.md', 332, 7, divided],
  ['testing.md', 817, 6, divided],
  ['eav.md', 362, 8, over + '; the first lesson, with an interactive example in each section, and nobody is dividing it yet'],
  ['rules.md', 293, 7, over + ', by one section; nobody is dividing it yet'],
]

const table = 'the table in scripts/page-size.mjs'
const entryFor = name => exceptions.find(([page]) =>
  page.startsWith('*') ? name.endsWith(page.slice(1)) : name === page)

// The lines of a page and its headings of the second level. A line inside a
// code fence is a line and is never a heading.
export function size(markdown) {
  const lines = markdown.split(/\r?\n/)
  if (lines.at(-1) === '') lines.pop()
  let fence = null, sections = 0
  for (const line of lines) {
    const mark = line.match(/^\s*(```|~~~)/)
    if (mark) fence = fence === null ? mark[1] : fence === mark[1] ? null : fence
    else if (fence === null && line.startsWith('## ')) sections++
  }
  return { lines: lines.length, sections }
}

export async function sizes(dir = new URL('../docs/', import.meta.url)) {
  const names = (await readdir(dir)).filter(name => name.endsWith('.md')).sort()
  return Promise.all(names.map(async name =>
    ({ name, ...size(await readFile(new URL(name, dir), 'utf8')) })))
}

// One message for each page that is past its ceiling, and for each entry of
// the table that no page needs any longer.
export function oversize(pages) {
  const faults = []
  const count = (n, word) => `${n} ${word}${n === 1 ? '' : 's'}`
  for (const { name, lines, sections } of pages) {
    const entry = entryFor(name)
    const [, maxLines, maxSections] = entry ?? [name, ceiling.lines, ceiling.sections]
    const past = [
      lines > maxLines && `${count(lines, 'line')}, and ${entry ? 'its' : 'the'} ceiling is ${maxLines}`,
      sections > maxSections && `${count(sections, 'section')} (headings that begin ##), and ${entry ? 'its' : 'the'} ceiling is ${maxSections}`,
    ].filter(Boolean)
    if (past.length) {
      faults.push(`docs/${name} has ${past.join('; and ')}.\n` + (entry
        ? `  The page was over the ceiling of ${ceiling.lines} lines and ${ceiling.sections} sections when the check was added. ${table[0].toUpperCase() + table.slice(1)} holds it to its size on that day, so it may shrink and may not grow.\n  Divide the page, or move the addition to a page of its own.`
        : `  A page past the ceiling should become two pages, each with few ideas.\n  An exception goes in ${table} and nowhere else: one line, with its reason.`))
    } else if (entry && entry[1] !== none && lines <= ceiling.lines && sections <= ceiling.sections) {
      faults.push(`docs/${name} has ${count(lines, 'line')} and ${count(sections, 'section')}, which is within the ceiling of ${ceiling.lines} and ${ceiling.sections}.\n  Remove its entry from ${table}, so that the page is held to the ceiling of every page.`)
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
    const held = !entry ? '' : entry[1] === none ? '  no ceiling' : `  own ceiling ${entry[1]} and ${entry[2]}`
    const mark = lines > ceiling.lines || sections > ceiling.sections ? '*' : ' '
    console.log(`${mark} ${name.padEnd(28)} ${String(lines).padStart(5)} lines ${String(sections).padStart(3)} sections${held}`)
  }
  const faults = oversize(pages)
  if (faults.length) {
    console.error('\n' + faults.join('\n\n'))
    process.exit(1)
  }
}
