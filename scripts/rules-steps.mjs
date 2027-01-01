// The pages that build the rules engine, one step to a page, and the check
// that each page starts from the engine that the page before it ends with.
//
// The engine is the `require` and every `defn` in a page's fences of Clojure.
// An example on these pages is a `def`. A page shows engine code in up to
// three places.
//   - The block that folds, headed "The engine so far": the engine as the page
//     before leaves it, so that the page can be run alone.
//   - A fence that opens with the `require`, outside that block: the engine
//     whole, as the page leaves it.
//   - Any other fence: a function that the page adds or changes. It replaces
//     the definition of the same name, as it does at a REPL.
// `tutorial.mjs` runs every one of those fences. This check reads them: the
// block that folds has to be the engine of the page before, an engine shown
// whole has to be that engine with the page's own definitions, and the page
// has to say how many lines the engine now has. A page has the block that
// folds, or the engine whole, or both.
import { fenceLines } from './lesson-check.mjs'

export const steps = ['rules', 'rules-acting', 'rules-settling', 'rules-session',
  'rules-priority', 'rules-inferred', 'rules-effects', 'rules-log', 'rules-changing',
  'rules-whole']
// A page that writes the engine anew. Nothing is carried to it, and the
// engine it shows whole is the engine.
export const anew = new Set(['rules', 'rules-session'])
const folds = '<summary>The engine so far'
const opening = "(require '[evacol.core :as d])"

// The definitions in some lines of code, as a map from name to text. A
// definition runs to the next form that begins at the margin.
function definitions(code) {
  const found = new Map()
  let name = null
  for (const line of code) {
    const head = line.match(/^\((?:defn-?\s+(\S+)|(require)\b)/)
    if (head) found.set(name = head[1] ?? head[2], [])
    else if (/^\S/.test(line)) name = null
    if (name !== null) found.get(name).push(line)
  }
  return new Map([...found].map(([name, lines]) => [name, lines.join('\n').trimEnd()]))
}

// The engine code of a page, by the place it is shown in.
export function shown(markdown) {
  const code = { carried: [], whole: [], defined: [] }
  let folded = false, into = null
  for (const { line, place, fence } of fenceLines(markdown)) {
    if (place === 'outside' && line.startsWith(folds)) folded = true
    else if (place === 'outside' && line.startsWith('</details>')) folded = false
    else if (place === 'open') into = null
    else if (place === 'inside' && fence.tag === 'clojure') {
      into ??= folded ? code.carried : line === opening ? code.whole : code.defined
      into.push(line)
    }
  }
  return Object.fromEntries(Object.entries(code).map(([place, lines]) => [place, definitions(lines)]))
}

// The lines of an engine printed as one block, a blank line between definitions.
export const lineCount = engine =>
  [...engine.values()].reduce((sum, text) => sum + text.split('\n').length + 1, -1)

const differing = (a, b) =>
  [...new Set([...a.keys(), ...b.keys()])].filter(name => a.get(name) !== b.get(name))

// Adds a fault for each page that is not as the steps require, and returns the
// engine's line count after each page. `read` gives the text of a page by name.
export async function checkSteps(read, faults) {
  const counts = []
  let engine = new Map()
  for (const name of steps) {
    const file = `docs/${name}.md`
    const markdown = await read(name)
    const { carried, whole, defined } = shown(markdown)
    const starts = anew.has(name)
    // A page that shows the engine whole and carries nothing is run from that.
    const stale = starts || (whole.size && !carried.size) ? [] : differing(carried, engine)
    if (stale.length) {
      faults.push(`${file} does not start from the engine of the page before it: ${stale.join(', ')} ${stale.length === 1 ? 'differs' : 'differ'}.\n  The first fence of the block that folds, headed "The engine so far", holds every definition of the engine as the page before it in the list of scripts/rules-steps.mjs leaves it, word for word.\n  Copy the definitions from that page, or change the function there.`)
    }
    engine = new Map([...(starts ? whole : engine), ...defined])
    const unlike = starts || !whole.size ? [] : differing(whole, engine)
    if (unlike.length) {
      faults.push(`${file} shows the engine whole, and it is not the engine that the page leaves: ${unlike.join(', ')} ${unlike.length === 1 ? 'differs' : 'differ'}.\n  The fence that opens with ${opening} holds the engine of the page before with the definitions that this page adds or changes.`)
    }
    const count = lineCount(engine)
    if (!new RegExp(`(?<!\\d)${count} lines`).test(markdown)) {
      faults.push(`${file} does not say that the engine now has ${count} lines.\n  Each page of the rules engine says how many lines the engine has after it, written as "${count} lines".`)
    }
    counts.push([name, count])
  }
  return counts
}
