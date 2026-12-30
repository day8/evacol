// The pages on live queries need re-frame2, which tutorial.mjs does not have.
// The integration project has it, so this script turns each of those pages
// into a namespace of that project, and `npm run test:integration` runs them.
//
// A page is treated as its own note tells a reader to treat it at the REPL
// of the integration project. The `ns` form, the functions and the
// registrations it shows belong to the project's files: they are not run,
// and each is compared with the form of the same name in the file. Every
// other form is run in order, in a namespace that has example.team under the
// alias team, with a keyword written ::name read as ::team/name, and each
// `;; =>` is compared with the value its form returns.
//
// Nothing else checks these pages, so what the script would pass over without
// a word fails it: a fence of code that it does not read, a value that it
// does not compare, and a typed form that registers.
import { mkdir, readFile, writeFile } from 'node:fs/promises'
import { checkSource, marker } from './lesson-check.mjs'

const root = new URL('../', import.meta.url)
const dir = new URL('out/live-pages-src/lesson/', root)
const pages = ['re-frame2', 'live-results', 'live-lists', 'live-lifetime', 'live-cost']
  .map(name => `docs/${name}.md`)
// A registration is looked for in the first file and then in the second.
// A function, a `def` and the `ns` form are those of the first.
const team = 'integration/src/example/team.cljs'
const fanout = 'integration/src/example/fanout.cljs'
// What the REPL's forms give a reader before the first form of a page.
const session = ['[lesson.check :as check]', '[example.team :as team]',
  '[re-frame.core :as rf]', '[re-frame.substrate.plain-atom :as plain]',
  '[evacol.live :as live]']
const adapter = '(rf/init! (live/adapter plain/adapter))'

// Brackets, strings and atoms, each with the line it starts on. Whitespace,
// commas and comments separate tokens and are not tokens.
function tokens(source) {
  const out = []
  let i = 0, line = 1
  while (i < source.length) {
    const c = source[i]
    if (c === '\n') { line++; i++; continue }
    if (/[\s,]/.test(c)) { i++; continue }
    if (c === ';') { while (i < source.length && source[i] !== '\n') i++; continue }
    const start = i, first = line
    if ('([{'.includes(c)) i++
    else if (')]}'.includes(c)) i++
    else if (c === '"') {
      for (i++; i < source.length && source[i] !== '"'; i++) {
        if (source[i] === '\\') i++
        if (source[i] === '\n') line++
      }
      i++
    } else if (c === '\\') {
      for (i += 2; i < source.length && /[a-z0-9]/i.test(source[i]);) i++
    } else {
      while (i < source.length && !/[\s,;()[\]{}"]/.test(source[i])) i++
    }
    const kind = '([{'.includes(c) ? 'open' : ')]}'.includes(c) ? 'close' : 'atom'
    out.push({ kind, text: source.slice(start, i), start, end: i, line: first, last: line })
  }
  return out
}

// The top-level forms of some source. A reader macro such as ' or @, and
// metadata such as ^:private, belong to the form that follows.
function topLevel(source, at) {
  const forms = []
  let depth = 0, open = []
  for (const token of tokens(source)) {
    open.push(token)
    if (token.kind === 'open') depth++
    if (token.kind === 'close') depth--
    if (depth < 0) throw new Error(`${at}:${token.line} has a closing bracket with no opening one`)
    const prefix = token.kind === 'atom' && /^(\^.*|[#'@`~]+|#_)$/.test(token.text)
    if (depth === 0 && !prefix) {
      forms.push({ tokens: open, line: open[0].line, last: token.last,
        text: source.slice(open[0].start, token.end) })
      open = []
    }
  }
  if (open.length) throw new Error(`${at}:${open[0].line} starts a form that does not end`)
  return forms
}

// What a form defines or registers, if it is one of the kinds that a page
// takes from the project: [kind, name].
function defines(form) {
  const [open, head, ...rest] = form.tokens
  if (open.text !== '(' || !head || head.kind !== 'atom') return null
  const name = rest.find(token => !token.text.startsWith('^'))
  if (head.text === 'ns') return ['ns', 'ns']
  if (['defn', 'defn-'].includes(head.text)) return ['function', name.text]
  if (head.text === 'def') return ['def', name.text]
  if (head.text.startsWith('rf/reg-')) return ['registration', `${head.text} ${name.text}`]
  return null
}

// A page may differ from the file in three things. Comments are not tokens.
// A page shows no ^:private. A page may leave out the docstring of `ns`.
function difference(shown, filed) {
  const a = shown.tokens.map(token => token.text).filter(text => text !== '^:private')
  let b = filed.tokens.map(token => token.text).filter(text => text !== '^:private')
  if (b[1] === 'ns' && b[3]?.startsWith('"') && !a[3]?.startsWith('"')) b = [...b.slice(0, 3), ...b.slice(4)]
  const at = a.findIndex((text, index) => text !== b[index])
  if (at < 0 && a.length === b.length) return null
  const from = at < 0 ? a.length : at
  const part = list => list.slice(Math.max(0, from - 8), from + 8).join(' ') || '(nothing more)'
  return [part(a), part(b)]
}

// The source of a form with each keyword written ::name read as ::team/name.
function aliased(source) {
  let out = '', from = 0
  for (const token of tokens(source)) {
    if (token.kind !== 'atom' || !/^::[^/]+$/.test(token.text)) continue
    out += source.slice(from, token.start) + '::team/' + token.text.slice(2)
    from = token.end
  }
  return out + source.slice(from)
}

const literal = text => '"' + text.replace(/\\/g, '\\\\').replace(/"/g, '\\"') + '"'

// The comment of a line of code: from the first ; that is not in a string.
function comment(line) {
  let quoted = false
  for (let i = 0; i < line.length; i++) {
    if (line[i] === '\\') i++
    else if (line[i] === '"') quoted = !quoted
    else if (line[i] === ';' && !quoted) return line.slice(i)
  }
  return ''
}

// A symbol that registers, under any namespace or alias: reg-sub, rf/reg-event.
const registers = token => token.kind === 'atom' && /^(?![:"\\])([^/]+\/)?reg-/.test(token.text)

async function projectForms(file) {
  const found = new Map()
  for (const form of topLevel(await readFile(new URL(file, root), 'utf8'), file)) {
    const what = defines(form)
    if (what) found.set(what[1], { ...form, file })
  }
  return found
}
const inTeam = await projectForms(team)
const inFanout = await projectForms(fanout)

const faults = []
let compared = 0

// One page as one namespace: a session of its own, with its own frame.
function lesson(file, markdown) {
  const body = []
  let checks = 0, fence = null
  const lines = markdown.split(/\r?\n/)
  const close = (first, code, results) => {
    const forms = topLevel(code.join('\n'), file)
    // A value belongs to the last form that ends on its line or above it.
    for (const result of results) {
      const form = forms.findLast(form => form.last <= result.line)
      const at = `${file}:${first + 1 + result.line}`
      if (!form) throw new Error(`${at} shows a value with no form before it in its fence`)
      if (form.expected !== undefined) throw new Error(`${at} shows a second value for one form`)
      if (!result.expected) throw new Error(`${at} needs a one-line expected value`)
      Object.assign(form, { expected: result.expected, at })
    }
    for (const form of forms) {
      const at = `${file}:${first + 1 + form.line}`
      const what = defines(form)
      const [kind, name] = what ?? []
      const filed = kind === 'registration' ? inTeam.get(name) ?? inFanout.get(name) : inTeam.get(name)
      if (what && kind !== 'def' && !filed) {
        faults.push(`${at} shows ${name === 'ns' ? 'an ns form' : name}, which is not in ${team}${kind === 'registration' ? ` or ${fanout}` : ''}.\n  A function or a registration on this page is the project's and is not run, so the file must have it.`)
        continue
      }
      if (filed) {
        compared++
        const differs = difference(form, filed)
        if (differs) {
          faults.push(`${at} shows ${name === 'ns' ? 'the ns form' : name}, and ${filed.file}:${filed.line} has another form of it.\n  page: ${differs[0]}\n  file: ${differs[1]}\n  A page may leave out comments, ^:private and the docstring of ns, and nothing else.`)
        }
      }
      // The project's own forms are loaded with example.team. A `def` is
      // neither a function nor a registration, so it is run as well.
      if (what && kind !== 'def') {
        if (form.expected !== undefined) throw new Error(`${form.at} shows a value for a form that is the project's and is not run`)
        continue
      }
      // A form that is run must not register. It would put its handler in
      // place of the project's, for this page and for the pages after it.
      const registering = form.tokens.find(registers)
      if (registering) {
        faults.push(`${file}:${first + 1 + registering.line} has ${registering.text} in a form that is run.\n  A registration is the project's. A page shows it at the top level of a fence with a head that begins rf/reg-, where it is compared with the project's file and not run.`)
        continue
      }
      if (form.expected === undefined) body.push(aliased(form.text))
      else {
        const label = `${form.at} ${form.text.replace(/\s+/g, ' ')}`
        body.push(`(check/expect! ${literal(label)} '${aliased(form.expected)}`, '  (fn []', aliased(form.text), '  ))')
        checks++
      }
    }
  }
  let first = 0, code = [], results = []
  for (const [index, line] of lines.entries()) {
    const at = `${file}:${index + 1}`
    if (/^(\s+```|\s*~~~)/.test(line)) {
      faults.push(`${at} is a fence line that is indented or is written with ~~~.\n  Only a fence that is written with \`\`\` at the left margin is read, so the code of this one would not be run.`)
      continue
    }
    if (line.startsWith('```')) {
      if (fence === null) {
        fence = line.slice(3).trim(); first = index; code = []; results = []
        if (/clj|clojure/i.test(fence) && fence !== 'cljs') {
          faults.push(`${at} opens a fence tagged \`${fence}\`.\n  Only a fence tagged exactly \`cljs\` is read, so the code of this one would not be run.`)
        }
      } else if (line.trim() === '```') {
        if (fence === 'cljs') close(first, code, results)
        fence = null
      }
      continue
    }
    if (fence !== 'cljs') continue
    const result = line.match(marker)
    if (!result && comment(line).includes('=>')) {
      faults.push(`${at} has a comment that holds => and is not written ;; =>.\n  Only a value written after ;; => is compared, so this one would not be.`)
    }
    code.push(result ? result[1] : line)
    if (result) results.push({ line: code.length, expected: result[2].trim() })
  }
  if (fence !== null) throw new Error(`${file} has an unclosed fence`)
  if (!checks) throw new Error(`${file} has no ;; => examples`)
  return { checks, body }
}

await mkdir(dir, { recursive: true })
// A namespace with a hyphen in its name is read from a file with an underscore.
const emit = (name, source) =>
  writeFile(new URL(name.replaceAll('-', '_') + '.cljs', dir), source)
await emit('check', checkSource)

const lessons = []
let total = 0
for (const file of pages) {
  const name = file.split('/').pop().slice(0, -3)
  const markdown = await readFile(new URL(file, root), 'utf8')
  let checks, body
  try {
    ({ checks, body } = lesson(file, markdown))
  } catch (error) {
    // What was refused before the page could not be read is still reported.
    if (faults.length) console.error(faults.join('\n\n') + '\n')
    throw error
  }
  await emit(name, `(ns lesson.${name}\n  (:require ${session.join('\n            ')}))\n\n${adapter}\n\n${body.join('\n')}\n`)
  lessons.push(`[lesson.${name}]`)
  total += checks
}

if (faults.length) {
  console.error(faults.join('\n\n'))
  console.error(`\nFAIL the pages on live queries are not as the check requires in ${faults.length} place${faults.length === 1 ? '' : 's'}`)
  process.exit(1)
}

await emit('runner', `(ns lesson.runner
  (:require ${lessons.join('\n            ')}))

(defn main []
  (println "PASS ${total} examples across ${pages.length} pages on live queries, which show ${compared} forms of the integration project as they are"))
`)
console.log(`${compared} forms shown on ${pages.length} pages are those of the integration project`)
