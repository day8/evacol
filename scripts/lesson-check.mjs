// What the two checkers of the documentation's examples share.
// `tutorial.mjs` runs the pages that need nothing but the library, and
// `live-pages.mjs` the pages that need re-frame2.

// The pages that need re-frame2. `live-pages.mjs` runs them, and
// `tutorial.mjs` reads the list to know that they are run.
export const livePages = ['re-frame2', 'live-results', 'live-lists', 'live-lifetime', 'live-cost']

// A line that shows a value: the code before `;; =>`, and the value.
export const marker = /^(.*?)\s*;;\s*=>\s*(.*)$/

// A fence that is not run says so by its tag. These are the tags, and what
// a fence with each one holds. A fence with any other tag, or with none, is
// refused, so a new kind is one line here. A tag that spells Clojure cannot
// be one of them: code that is not meant to run is tagged `text`.
export const unrun = {
  text: 'a figure, a formula, printed output, or code that is not meant to run',
  edn: 'data that is read and not evaluated: facts, a query or a map of settings',
  sh: 'a command line',
  powershell: 'a command line for PowerShell',
}
const marked = tag => Object.hasOwn(unrun, tag)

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

// Every line of a page with its place: `outside` every fence, the line that
// does `open` one, a line `inside` one, or the line that does `close` one.
// One reader, so that every check agrees on where a fence ends.
//
// A fence line is three or more backticks or tildes, at the margin, indented,
// or after the > of a quotation. A fence is closed by a line of the same
// character, at least as many of them and nothing after, in a quotation of
// the same depth. Every other line of an open fence is inside it, whatever it
// begins with. A fence that is still open at the end is told by a last item
// whose place is `unclosed`.
export function* fenceLines(markdown) {
  const quotes = prefix => prefix.replace(/\s/g, '')
  let fence = null
  for (const [index, line] of markdown.split(/\r?\n/).entries()) {
    const mark = line.match(/^([\s>]*)(`{3,}|~{3,})(.*)$/)
    if (fence === null) {
      if (!mark) yield { index, line, place: 'outside' }
      else {
        fence = { first: index, prefix: mark[1], ticks: mark[2], tag: mark[3].trim() }
        yield { index, line, place: 'open', fence }
      }
    } else if (mark && mark[2][0] === fence.ticks[0] && mark[2].length >= fence.ticks.length &&
               !mark[3].trim() && quotes(mark[1]) === quotes(fence.prefix)) {
      yield { index, line, place: 'close', fence }
      fence = null
    } else yield { index, line, place: 'inside', fence }
  }
  if (fence !== null) yield { index: fence.first, line: '', place: 'unclosed', fence }
}

// The fences of a page, in order. Each is { tag, first, run, clojure, code }:
// `first` is the index of its opening line, `code` the lines between its two
// fence lines, `run` whether it is one that the caller runs, and `clojure`
// whether its tag spells Clojure. `runTag` is the one tag that is run, or
// null for a page that no script runs.
//
// A fence is run when it is tagged exactly `runTag` and written with ``` at
// the left margin. A page's examples are checked by nothing else, so what a
// script would pass over without a word is a fault, added to `faults` with
// its page and line:
//   - a fence of code that is indented, in a quotation or written with more
//     than three backticks, and any fence written with ~~~;
//   - a fence whose tag is another spelling of Clojure, on a page that is run;
//   - a fence that is not run and whose tag is not in the table above;
//   - a value after ;; => in a fence that is not run, or outside every fence;
//   - a form that begins with ( at the left margin of an `edn` fence;
//   - a comment in a fence that is run that holds => and is not ;; =>.
// A fence that is not run may be indented, as in a list item or a callout.
export function fences(file, markdown, runTag, faults) {
  const found = []
  const kinds = Object.keys(unrun).map(tag => '`' + tag + '`').join(', ')
  const margin = 'Write the fence at the left margin, outside the list, the callout or the quotation. A block that folds is written <details markdown="1"> with its fences at the margin.'
  const elsewhere = runTag ? `Tag the fence \`${runTag}\`` : 'Put the example on a page that is run'
  // Prose may name the marker, written `;; =>` in a code span by itself.
  const named = line => line.replace(/`;;\s*=>`/g, '')
  let now = null
  for (const { index, line, place, fence } of fenceLines(markdown)) {
    const at = `${file}:${index + 1}`
    if (place === 'unclosed') throw new Error(`${at} opens a fence that is not closed`)
    if (place === 'outside') {
      if (marker.test(named(line))) {
        faults.push(`${at} shows a value after ;; => outside a fence.\n  ${runTag ? `Only a fence tagged \`${runTag}\` at the left margin is run` : 'No script runs this page'}, so nothing compares this value. ${runTag ? 'Put the code in such a fence' : elsewhere}.`)
      }
      continue
    }
    if (place === 'open') {
      const { tag, prefix, ticks } = fence
      const plain = prefix === '' && ticks === '```'
      now = { tag, first: index, run: tag === runTag && plain, clojure: clojureTag(tag), code: [] }
      if (ticks[0] === '~') {
        faults.push(`${at} opens a fence with ~~~.\n  Only a fence that is written with \`\`\` is read. Write it with \`\`\`.`)
      } else if (tag === runTag && prefix !== '') {
        faults.push(`${at} opens a fence tagged \`${tag}\` that is indented or in a quotation.\n  Only a fence at the left margin is run, so the code of this one would not be.\n  ${margin}`)
      } else if (tag === runTag && !plain) {
        faults.push(`${at} opens a fence tagged \`${tag}\` with more than three backticks.\n  Only a fence that is written with \`\`\` is run, so the code of this one would not be.`)
      } else if (now.clojure && !now.run) {
        // On a page that no script runs, the caller counts the fences of Clojure.
        if (runTag !== null) {
          faults.push(`${at} opens a fence tagged \`${tag}\`.\n  Only a fence tagged exactly \`${runTag}\` is read, so the code of this one would not be run.\n  If the fence is not meant to run, tag it \`text\`.`)
        }
      } else if (!now.run && !marked(tag)) {
        faults.push(`${at} opens a fence ${tag ? 'tagged `' + tag + '`' : 'with no tag'}.\n  A fence that is not run says so by its tag, which is one of ${kinds}. The table of those tags is in scripts/lesson-check.mjs.`)
      }
      continue
    }
    if (place === 'close') {
      if (now.run && !line.startsWith('```')) {
        faults.push(`${at} closes the fence of line ${now.first + 1} with a line that is indented.\n  The builder may not end the fence there. Write the closing \`\`\` at the left margin.`)
      }
      found.push(now)
      now = null
      continue
    }
    // A line that would open a fence, placed as the line that opened this
    // fence of three backticks is: the fence before it was not closed.
    if (fence.ticks === '```' && line.startsWith(fence.prefix + '```')) {
      throw new Error(`${at} opens a fence inside the fence that line ${fence.first + 1} opens.\n  Close the first fence. A fence that shows a fence is written with four backticks.`)
    }
    now.code.push(line)
    if (now.run) {
      if (!marker.test(line) && comment(line).includes('=>')) {
        faults.push(`${at} has a comment that holds => and is not written ;; =>.\n  Only a value written after ;; => is compared, so this one would not be.`)
      }
    } else if (!marked(now.tag)) {
      // Refused at its fence line, or a fence of Clojure on a page that is not run.
    } else if (marker.test(line)) {
      faults.push(`${at} shows a value after ;; => in a fence tagged \`${now.tag}\`.\n  That fence is not run, so nothing compares the value. ${elsewhere}, or take the value out.`)
    } else if (now.tag === 'edn' && (line.startsWith(fence.prefix) ? line.slice(fence.prefix.length) : line).startsWith('(')) {
      faults.push(`${at} begins a form with ( in a fence tagged \`edn\`.\n  A fence of data holds no call, and this one would not be run. If it is code, ${elsewhere[0].toLowerCase() + elsewhere.slice(1)}.\n  If it is a clause shown alone, show it inside its query, or tag the fence \`text\`.`)
    }
  }
  return found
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
