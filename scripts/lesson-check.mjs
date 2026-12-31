// What the two checkers of the documentation's examples share.
// `tutorial.mjs` runs the pages that need nothing but the library, and
// `live-pages.mjs` the pages that need re-frame2.

// The pages that need re-frame2. `live-pages.mjs` runs them, and
// `tutorial.mjs` reads the list to know that they are run.
export const livePages = ['re-frame2', 'live-results', 'live-lists', 'live-lifetime', 'live-cost']

// A line that shows a value: the code before `;; =>`, and the value.
export const marker = /^(.*?)\s*;;\s*=>\s*(.*)$/

// On a page that is run, a fence that is not run says so by its tag. These
// are the tags, and what a fence with each one holds. A fence with any
// other tag, or with none, is refused, so a new kind is one line here.
export const unrun = {
  text: 'a figure, a formula or printed output',
  edn: 'data that is read and not evaluated: facts, a query or a map of settings',
  sh: 'a command line',
}

// Whether a tag is a spelling of Clojure: clojure, clj, cljs, ClojureScript.
export const clojureTag = tag => /clj|clojure/i.test(tag)

// The comment of a line of code: from the first ; that is not in a string.
export function comment(line) {
  let quoted = false
  for (let i = 0; i < line.length; i++) {
    if (line[i] === '\\') i++
    else if (line[i] === '"') quoted = !quoted
    else if (line[i] === ';' && !quoted) return line.slice(i)
  }
  return ''
}

// The fences of a page that is run, in order. Each is { tag, first, run,
// code }: `first` is the index of its opening line, `code` the lines
// between its two fence lines, and `run` whether its tag is exactly
// `runTag`, the one tag that the caller runs.
//
// A page's examples are checked by nothing else, so what a script would
// pass over without a word is a fault, added to `faults` with its page and
// line: a fence line that is not read as one, a fence of code under a tag
// that is not run, a fence with a tag that is not in the table above, a
// value or a call in a fence that is not run, and a value that is not
// written after ;; =>.
export function fences(file, markdown, runTag, faults) {
  const found = []
  const kinds = Object.keys(unrun).map(tag => '`' + tag + '`').join(', ')
  let open = null
  for (const [index, line] of markdown.split(/\r?\n/).entries()) {
    const at = `${file}:${index + 1}`
    if (/^(\s+```|\s*~~~)/.test(line)) {
      faults.push(`${at} is a fence line that is indented or is written with ~~~.\n  Only a fence that is written with \`\`\` at the left margin is read, so the code of this one would not be run.`)
      continue
    }
    if (line.startsWith('```')) {
      if (open === null) {
        const tag = line.slice(3).trim()
        open = { tag, first: index, run: tag === runTag, code: [] }
        if (!open.run && clojureTag(tag)) {
          faults.push(`${at} opens a fence tagged \`${tag}\`.\n  Only a fence tagged exactly \`${runTag}\` is read, so the code of this one would not be run.`)
        } else if (!open.run && !(tag in unrun)) {
          faults.push(`${at} opens a fence ${tag ? 'tagged `' + tag + '`' : 'with no tag'}.\n  A fence that is not run says so by its tag, which is one of ${kinds}. The table of those tags is in scripts/lesson-check.mjs.`)
        }
      } else if (line.trim() === '```') {
        found.push(open)
        open = null
      } else {
        throw new Error(`${at} opens a fence inside the fence that line ${open.first + 1} opens`)
      }
      continue
    }
    if (open === null) continue
    open.code.push(line)
    if (open.run) {
      if (!marker.test(line) && comment(line).includes('=>')) {
        faults.push(`${at} has a comment that holds => and is not written ;; =>.\n  Only a value written after ;; => is compared, so this one would not be.`)
      }
    } else if (!(open.tag in unrun)) {
      // The fence line is refused already, which covers what the fence holds.
    } else if (marker.test(line)) {
      faults.push(`${at} shows a value after ;; => in a fence tagged \`${open.tag}\`.\n  That fence is not run, so nothing compares the value. Tag the fence \`${runTag}\`, or take the value out.`)
    } else if (open.tag === 'edn' && line.startsWith('(')) {
      faults.push(`${at} begins a form with ( in a fence tagged \`edn\`.\n  A fence of data holds no call, and this one would not be run. Tag the fence \`${runTag}\`, or \`text\` if it is a sketch that cannot run.`)
    }
  }
  if (open !== null) throw new Error(`${file} has an unclosed fence`)
  return found
}

// The lines on which a page opens a fence tagged with a spelling of
// Clojure, however the fence is written. For a page that neither script runs.
export function clojureFences(markdown) {
  const lines = []
  let open = null
  for (const [index, line] of markdown.split(/\r?\n/).entries()) {
    const mark = line.match(/^\s*(```|~~~)(.*)$/)
    if (!mark) continue
    if (open === null) {
      open = mark[1]
      if (clojureTag(mark[2])) lines.push(index + 1)
    } else if (open === mark[1] && !mark[2].trim()) open = null
  }
  return lines
}

// The namespace that compares a value shown with the value the code returns.
export const checkSource = `(ns lesson.check)

(defn expect! [at expected evaluate]
  (let [actual (try (evaluate)
                    (catch :default error
                      (throw (ex-info (str at " threw " error) {} error))))]
    (when-not (= expected actual)
      (throw (js/Error. (str at " expected " (pr-str expected)
                             " but got " (pr-str actual)))))
    (println at "=>" (pr-str actual))))
`
