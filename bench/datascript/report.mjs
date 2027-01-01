import assert from 'node:assert/strict'
import { execFileSync } from 'node:child_process'
import { readFile, writeFile } from 'node:fs/promises'
import { cpus, type } from 'node:os'
import { pathToFileURL } from 'node:url'

const here = file => new URL(file, import.meta.url)
const read = file => readFile(here(file), 'utf8')
const csvFile = 'results.csv', infoFile = 'results.json'
const markdown = '../../docs/datascript-benchmarks.md', interactive = 'comparison.html'
const suites = { employees: [4096, 16384], people: [2000, 20000], joins: [2000, 20000], nested: [2000, 20000], writes: [128, 1024], create: [128, 1024], keyed: [128, 1024], choices: [2000, 20000], optional: [2000, 20000], forms: [2000, 20000], rules: [2000, 20000], ordered: [2000, 20000], graphs: [null] }
const fmt = n => n.toLocaleString('en-US')
const labels = {
  'employees': {
    'edit+query': 'Give one raise, then find eligible engineers',
    'eligible': 'Find engineers earning at least $100,000',
    'pay>=140000': 'Find employees earning at least $140,000',
    'indexed-dept': 'Find all engineers by indexed department',
    'count-by-dept': 'Count employees in two indexed departments',
    'pull': 'Fetch one complete employee by ID',
    'edit': 'Change one value',
    'build-view': 'Create the eligible engineers view',
    'edit+view': 'Give one raise and read the maintained result',
    'load': 'Load employees in a single transaction',
    'count-unindexed-16': 'Count employees in 16 teams without an index',
    'count-unindexed-1024': 'Count employees in 1,024 teams without an index',
    'count-by-dept-filtered': 'Count people earning at least $100,000 by department'
  },
  'people': {
    'q1': 'Find IDs for people named Ivan',
    'q2': 'Return IDs and ages for people named Ivan',
    'q3': 'Return IDs and ages for men named Ivan',
    'q4': 'Return IDs, surnames and ages for men named Ivan',
    'q4-early': 'Return the same answer with both filters first',
    'q5-miss': 'Find aliases by name and age, no hits',
    'q5-hit': 'Find aliases by name and age, with hits',
    'qpred1': 'Return IDs and salaries above $50,000',
    'qpred2': 'Return IDs and salaries using a supplied threshold',
    'salary-count': 'Count salaries above $50,000',
    'salary-ids': 'Return IDs with salaries above $50,000',
    'q4-build': 'Build the three-field result as a view',
    'edit': 'Change one value',
    'q4-edit+fresh': 'Edit and run the three-field query again',
    'q4-edit+maintain': 'Apply one edit with that view active',
    'q4-read': 'Read the existing view and its result count',
    'q4-edit+view': 'Edit and read the maintained three-field result',
    'pull-40-ordered': 'Fetch 40 consecutive IDs',
    'pull-40-scattered': 'Fetch 40 scattered IDs',
    'pull-1024-ordered': 'Fetch 1,024 consecutive IDs',
    'pull-1024-scattered': 'Fetch 1,024 scattered IDs'
  },
  'joins': {
    'follows': 'Find the people an Ivan follows',
    'follows-age': 'Return those people with their ages',
    'followers': 'Find the people who follow an Ivan',
    'two-steps': 'Find the people two follows away from an Ivan',
    'both-ends': 'Find the men an Ivan follows',
    'both-ends-reversed': 'Return the same answer starting from the men',
    'all-follows': 'Return every follow with the age of the person followed',
    'same-surname': 'Find everyone with the surname of person 1',
    'same-age': 'Find pairs of Ivans who are the same age'
  },
  'nested': {
    'leader-40': 'Fetch 40 people, each with their leader',
    'leader-40-singly': 'Fetch the same 40 people with one call each',
    'leader-1024': 'Fetch 1,024 people, each with their leader',
    'leader-1024-scattered': 'Fetch 1,024 scattered people, each with their leader',
    'leader-1024-by-hand': 'Build the same 1,024 maps from two flat pulls',
    'follows-1024': 'Fetch 1,024 people, each with the three they follow',
    'led-1024': 'Fetch 1,024 people, each with the three they lead',
    'chain-1024': 'Fetch 1,024 people, each with every leader above them',
    'tree': 'Fetch one person with everyone below them'
  },
  'writes': {
    'add-fact': 'Add people, one transaction per fact',
    'add-person': 'Add people, one transaction per person',
    'add-64-people': 'Add people, 64 per transaction',
    'add-all': 'Add people in one transaction',
    'retract-ordered': 'Remove odd IDs individually in order',
    'retract-scattered': 'Remove odd IDs individually in scattered order',
    'retract-batch': 'Remove odd IDs in one transaction',
    'add-person-block64': 'One transaction per person, 64-row blocks',
    'retract-scattered-block64': 'Scattered removals, 64-row blocks'
  },
  'create': {
    'temp-all': 'Create people with temporary IDs in one transaction',
    'auto-all': 'Create people from maps with no ID in one transaction',
    'temp-person': 'Create people with temporary IDs, one transaction per person',
    'temp-follows': 'Create people who follow each other in one transaction',
    'temp-existing': 'Create as many again in a database that holds them',
    'explicit-all': 'Add the same people with explicit IDs in one transaction',
    'explicit-person': 'Add the same people with explicit IDs, one transaction per person',
    'explicit-follows': 'Add people who follow each other, with explicit IDs',
    'explicit-existing': 'Add as many again with explicit IDs'
  },
  'keyed': {
    'upsert-all': 'Update everyone from maps keyed by email, in one transaction',
    'upsert-temp': 'The same maps, each with a temporary ID',
    'upsert-person': 'Update everyone by email, one transaction per person',
    'upsert-back': 'Maps keyed by email, each referring to an earlier map',
    'upsert-forward': 'The first 128 people as maps keyed by email, each referring to later maps',
    'upsert-half': 'Update half of the people and create the other half',
    'load-keyed': 'Load people keyed by email into an empty database',
    'ref-person': 'Set a value by lookup ref, one transaction per person',
    'ref-all': 'Set a value by lookup ref for everyone in one transaction',
    'pull-ref': 'Fetch 1,024 scattered people by lookup ref',
    'id-all': 'Update everyone from maps with explicit IDs',
    'id-person': 'Update everyone by explicit ID, one transaction per person',
    'id-back': 'Maps with explicit IDs, each referring to an earlier map',
    'id-forward': 'The first 128 people as maps with explicit IDs, each referring to later maps',
    'id-set-person': 'Set a value by ID, one transaction per person',
    'id-set-all': 'Set a value by ID for everyone in one transaction',
    'pull-id': 'Fetch the same 1,024 people by ID'
  },
  'choices': {
    'in-names-2': 'Find people with either of two names',
    'in-names-q4': 'Return IDs, surnames and ages for men with either name',
    'in-count': 'Count the people with each of three names',
    'in-pairs': 'Find people who match one of eight pairs of name and age',
    'in-surnames-16': 'Return IDs and surnames for 16 surnames',
    'in-surnames-16-indexed': 'The same 16 surnames, with the surname indexed',
    'in-ids-40': 'Return names and ages for 40 scattered IDs',
    'in-ids-1024': 'Return names and ages for 1,024 scattered IDs',
    'in-after-lookup': 'Return salaries of the Ivans with one of 16 surnames',
    'or-two': 'Find people named Ivan or aged 35',
    'or-count': 'Count people named Ivan or aged 35',
    'or-then-join': 'Return surnames and ages of men named Ivan or surnamed L7',
    'or-after-join': 'Return salaries of Ivans under 20 or paid over $90,000',
    'or-join': 'Find Ivans aged 35 or known as A3',
    'in-names-edit+fresh': 'Edit and run the two-name query again',
    'in-names-build': 'Build the two-name result as a view',
    'in-names-edit+view': 'Edit and read the maintained two-name result',
    'or-edit+fresh': 'Edit and run the name-or-age query again',
    'or-build': 'Build the name-or-age result as a view',
    'or-edit+view': 'Edit and read the maintained name-or-age result'
  },
  'optional': {
    'get-else': 'Return every person with their salary, or 0',
    'get-else-count': 'Count people whose salary, or 0, is under $50,000',
    'missing': 'Find the people with no salary',
    'pull-flat-40': 'Return a map of three attributes for each of 40 people',
    'pull-flat-1024': 'The same map for 1,024 scattered people',
    'pull-nested-40': 'Return a map with the leader inside for each of 40 people',
    'pull-nested-1024': 'The same nested map for 1,024 scattered people',
    'pull-where': 'Return a map of three attributes for everyone named Ivan',
    'pull-where-nested': 'Return a map with the leader inside for everyone named Ivan',
    'pull-where-by-hand': 'Query the Ivans, then pull their maps in a second call',
    'pull-view-build': 'Build the nested maps of the Ivans as a view',
    'pull-view-own-edit+fresh': 'Change an Ivan\'s age and run the query again',
    'pull-view-own-edit+view': 'Change an Ivan\'s age and read the view',
    'pull-view-leader-edit+fresh': 'Change a leader\'s age and run the query again',
    'pull-view-leader-edit+view': 'Change a leader\'s age and read the view',
    'pull-view-enter-edit+fresh': 'Name one more person Ivan and run the query again',
    'pull-view-enter-edit+view': 'Name one more person Ivan and read the view',
    'pull-view-leave-edit+fresh': 'Rename an Ivan and run the query again',
    'pull-view-leave-edit+view': 'Rename an Ivan and read the view',
    'pull-view-flat-edit+fresh': 'Change an Ivan\'s age and run the flat query again',
    'pull-view-flat-edit+view': 'Change an Ivan\'s age and read the view of flat maps',
    'pull-view-team-edit+view': 'Change the age of someone an Ivan leads and read the view of teams'
  },
  'forms': {
    'scalar-count': 'Count the Ivans, as one number',
    'tuple-range': 'Count the Ivans with their lowest and highest age, as one row',
    'collection-ids': 'Return the IDs of the Ivans, as a vector',
    'keyed-rows': 'Return each Ivan\'s ID and age, as a map for each row',
    'collection-maps': 'Return a map for each Ivan, as a vector',
    'rows-of-maps': 'Return a map for each Ivan, as rows',
    'maps-by-hand': 'Query the Ivans, then pull their maps in a second call',
    'count-edit+fresh': 'Name one more person Ivan and count again',
    'count-edit+view': 'Name one more person Ivan and read the maintained count',
    'ids-edit+fresh': 'Name one more person Ivan and return the vector of IDs again',
    'ids-edit+view': 'Name one more person Ivan and read the maintained vector of IDs',
    'maps-edit+fresh': 'Change an Ivan\'s age and return the vector of maps again',
    'maps-edit+view': 'Change an Ivan\'s age and read the maintained vector of maps',
    'order-edit+fresh': 'Change an age, query every age, sort and take 20',
    'order-build': 'Build the view of every age and ID',
    'order-edit+view': 'Change an age, read that view, sort and take 20',
    'order-edit+view+maps': 'The same, then pull the maps of those 20',
    'order-maps-build': 'Build the view of every age and map',
    'order-maps-edit+view': 'Change an age, read the view of maps, sort and take 20'
  },
  'rules': {
    'rule-one': 'Return IDs, surnames and ages for men named Ivan, with two tests as rules',
    'rule-one-written': 'The same query with its clauses written out',
    'rule-nested': 'The same answer through one rule that calls the other two',
    'rule-nested-written': 'That query written out, both tests first',
    'rule-two': 'Find people named Ivan or aged 35, as a rule of two definitions',
    'rule-two-written': 'The same query written as an or',
    'rule-two-after': 'Find Ivans aged 35 or known as A3, as a rule of two definitions',
    'rule-two-after-written': 'The same query written as an or-join',
    'rule-one-edit+fresh': 'Edit and run the query of one-definition rules again',
    'rule-one-build': 'Build its result as a view',
    'rule-one-edit+view': 'Edit and read the maintained result',
    'rule-two-edit+fresh': 'Edit and run the query of the two-definition rule again',
    'rule-two-build': 'Build its result as a view',
    'rule-two-edit+view': 'Edit and read the maintained result'
  },
  'ordered': {
    'order-top-20': 'Return the 20 highest salaries, highest first',
    'order-all': 'Return every salary, highest first',
    'order-names-20': 'Return the first 20 people by surname',
    'order-names-all': 'Return everyone by surname',
    'order-cards-20': 'Return a map for each of the 20 best paid',
    'order-keys-20': 'Return the 20 highest salaries, each row as a map',
    'order-first': 'Return the highest salary and whose it is, as one row',
    'order-enter-edit+fresh': 'Raise someone into the 20 best paid and run the query again',
    'order-by-hand-edit+view': 'Raise someone, read a view of every salary, and sort and take in the caller',
    'order-view-build': 'Build the 20 highest salaries as a view',
    'order-view-outside-edit+view': 'Change a salary below the window and read the view',
    'order-view-enter-edit+view': 'Raise someone into the window and read the view',
    'order-view-leave-edit+view': 'Lower the best paid out of the window and read the view',
    'order-keys-enter-edit+view': 'Raise someone into the window and read the view of rows as maps',
    'order-first-enter-edit+view': 'Raise someone to the top and read the view of the first row',
    'order-cards-build': 'Build the maps of the 20 best paid as a view',
    'order-cards-outside-edit+view': 'Change the age of someone below the window and read the view of maps',
    'order-cards-inside-edit+view': 'Change the age of someone in the window and read the view of maps',
    'order-cards-enter-edit+view': 'Raise someone into the window and read the view of maps',
    'order-all-build': 'Build every salary in order as a view',
    'order-all-edit+view': 'Raise someone to the top of every salary in order and read the view'
  },
  'graphs': {}
}
const shapes = ['wide-3x3', 'wide-5x3', 'wide-7x3', 'wide-4x6', 'long-10x3', 'long-30x3', 'long-30x5']
function shapeName(shape) {
  const [kind, depth, width] = shape.split(/[-x]/)
  return kind === 'wide' ? `Tree of depth ${depth}, ${width} children` : `${width} chains of ${depth} edges`
}
for (const shape of shapes) {
  labels.graphs[`${shape}-build`] = `${shapeName(shape)} • build`
  labels.graphs[`${shape}-cut+view`] = `${shapeName(shape)} • cut a root edge`
}
const solo = new Set(['build-view', 'edit+view', 'q4-build', 'q4-edit+maintain', 'q4-read',
  'q4-edit+view', 'add-person-block64', 'retract-scattered-block64', 'leader-1024-by-hand',
  'explicit-all', 'explicit-person', 'explicit-follows', 'explicit-existing',
  'id-all', 'id-person', 'id-back', 'id-forward', 'id-set-person', 'id-set-all', 'pull-id',
  'in-names-build', 'in-names-edit+view', 'or-build', 'or-edit+view',
  'pull-where-by-hand', 'pull-view-build', 'pull-view-own-edit+view', 'pull-view-leader-edit+view',
  'pull-view-enter-edit+view', 'pull-view-leave-edit+view', 'pull-view-flat-edit+view',
  'pull-view-team-edit+view', 'count-edit+view', 'ids-edit+view', 'maps-edit+view', 'order-build',
  'order-edit+view', 'order-edit+view+maps', 'order-maps-build', 'order-maps-edit+view',
  'rule-one-build', 'rule-one-edit+view', 'rule-two-build', 'rule-two-edit+view',
  'order-by-hand-edit+view', 'order-view-build', 'order-view-outside-edit+view', 'order-view-enter-edit+view',
  'order-view-leave-edit+view', 'order-keys-enter-edit+view', 'order-first-enter-edit+view',
  'order-cards-build', 'order-cards-outside-edit+view',
  'order-cards-inside-edit+view', 'order-cards-enter-edit+view', 'order-all-build',
  'order-all-edit+view'])

// run.mjs emits a fixed, unquoted schema. Reject a subset, duplicates or
// malformed numbers instead of silently comparing different sets of pages.
export function summarise(csv) {
  const [header, ...lines] = csv.trimEnd().split(/\r?\n/)
  assert.equal(header, 'suite,people,operation,tuples,facts,page,samples,evacol_calls,datascript_calls,evacol_ms,datascript_ms')
  const cases = new Map()
  for (const [suite, sizes] of Object.entries(suites)) {
    for (const n of sizes) for (const op of Object.keys(labels[suite])) {
      cases.set([suite, n, op].join('/'), {suite, n, op, label: labels[suite][op], pages: new Map()})
    }
  }
  for (const line of lines) {
    const parts = line.split(',')
    const [s, n, op, rows, facts, page, samples, ac, bc, a, b] = parts
    const item = cases.get([s, n, op].join('/'))
    const positive = x => Number.isFinite(+x) && +x > 0
    const calls = x => positive(x) && Number.isInteger(+x)
    assert(item && parts.length === 11 && /^[123]$/.test(page) && !item.pages.has(page), line)
    assert(calls(ac) && positive(a) && (solo.has(op) ? bc === '' && b === '' : calls(bc) && positive(b)), line)
    assert.equal(+samples, s === 'writes' || s === 'create' || s === 'graphs' || op === 'load' || op === 'q4-build' ||
      (s === 'keyed' && !op.startsWith('pull')) ? 7 : 21)
    const signature = [rows, facts, ac, bc].join()
    if (item.pages.size) assert.equal(item.signature, signature, line)
    item.signature = signature
    if (rows || facts) assert(/^\d+$/.test(rows || facts), line)
    item.count = rows || facts ? +(rows || facts) : null
    item.pages.set(page, [+a, b ? +b : null])
  }
  return [...cases.values()].map(({suite, n, op, label, pages, count}) => {
    assert.equal(pages.size, 3, `Missing page for ${suite}/${n}/${op}`)
    const median = i => [...pages.values()].map(pair => pair[i]).sort((x, y) => x - y)[1]
    const a = median(0), b = median(1)
    const win = b === null ? 'single' : a === b ? 'tie' : a < b ? 'ec' : 'ds'
    return {s: suite, n, op, label, a, b, count, win, ratio: b === null ? null : Math.max(a, b) / Math.min(a, b)}
  })
}

const ms = x => `${Number(x.toPrecision(4))} ms`
function times({a, b}) {
  const time = x => x === null ? '—' : Math.max(a, b) < 0.1 ? `${Number((1000*x).toPrecision(4))} µs` : ms(x)
  return [time(a), time(b)]
}
function faster({win, ratio}) {
  if (win === 'single') return '—'
  if (win === 'tie') return 'Equal'
  return `${win === 'ec' ? 'EvaCol' : 'DataScript'} ${Number(ratio.toPrecision(3))}×`
}
// The first `text` columns hold words and the rest hold figures.
function table(headers, rows, text = 1) {
  const line = cells => `| ${cells.join(' | ')} |`
  return [line(headers), line(headers.map((_, i) => i < text ? '---' : '---:')), ...rows.map(line)].join('\n')
}
function sections(rows, info) {
  const get = (s, op, n = suites[s].at(-1)) => {
    const row = rows.find(r => r.s === s && r.n === n && r.op === op)
    assert(row, `Missing ${s}/${op}/${n}`)
    return row
  }
  const comparison = (s, ops, count = false) => table(
    ['Operation', ...(count ? [count === true ? 'Results' : count] : []), 'EvaCol', 'DataScript', 'Lower time'],
    ops.map(op => {
      const r = get(s, op)
      return [r.label, ...(count ? [fmt(r.count)] : []), ...times(r), faster(r)]
    }))
  const group = winner => rows.filter(r => r.win === winner).length
  const paired = rows.length - group('single')
  const build = get('employees', 'build-view').a
  const fresh = get('employees', 'edit+query').a
  const live = get('employees', 'edit+view').a
  const payoff = fresh > live
    ? `At that rate, **${Math.ceil(build / (fresh - live))} edits and reads** would recover the build cost.`
    : 'At these timings, repeated edits and reads would never recover the build cost.'
  return {
    run: `${info.date} · [EvaCol ${info.commit.slice(0,7)}](https://github.com/day8/evacol/tree/${info.commit}) · DataScript ${info.datascript} · Chromium ${info.chromium}`,
    overview: `Of ${paired} paired cases, EvaCol had the lower median in **${group('ec')}**, DataScript in **${group('ds')}**, and ${group('tie')} tied. Another ${group('single')} measured EvaCol alone.`,
    // One case for each kind of work, from EvaCol's widest lead to DataScript's.
    summary: table(['Kind of work', 'Measured case', 'EvaCol', 'DataScript', 'Lower time'],
      [['A count', 'people', 'salary-count'],
        ['A count for each group', 'employees', 'count-unindexed-16'],
        ['Records with the records they refer to', 'nested', 'leader-1024'],
        ['Several conditions on one entity', 'people', 'q4'],
        ['A bulk load', 'employees', 'load'],
        ['Records by ID', 'people', 'pull-40-scattered'],
        ['A large result', 'people', 'qpred1'],
        ['A join between entities', 'joins', 'follows'],
        ['A join with a large result', 'joins', 'all-follows'],
        ['A recursive closure, built from nothing', 'graphs', 'wide-7x3-build'],
        ['One person to a transaction', 'writes', 'add-person'],
        ['One removal to a transaction', 'writes', 'retract-scattered']]
        .map(([kind, s, op]) => [kind, get(s, op)])
        .sort(([, x], [, y]) => (y.win === 'ec' ? y.ratio : -y.ratio) - (x.win === 'ec' ? x.ratio : -x.ratio))
        .map(([kind, r]) => [kind, r.label, ...times(r), faster(r)]), 2),
    people: comparison('people', ['q1', 'q2', 'q3', 'q4', 'q4-early', 'q5-miss', 'q5-hit'], true),
    joins: comparison('joins', Object.keys(labels.joins), true),
    salary: comparison('people', ['salary-count', 'salary-ids', 'qpred1', 'qpred2'], true),
    inputs: comparison('choices', ['in-names-2', 'in-names-q4', 'in-count', 'in-pairs', 'in-surnames-16',
      'in-surnames-16-indexed', 'in-ids-40', 'in-ids-1024', 'in-after-lookup'], true),
    disjunctions: comparison('choices', ['or-two', 'or-count', 'or-then-join', 'or-after-join', 'or-join'], true),
    choiceViews: comparison('choices', ['in-names-edit+fresh', 'in-names-build', 'in-names-edit+view',
      'or-edit+fresh', 'or-build', 'or-edit+view']),
    optionalValues: comparison('optional', ['get-else', 'get-else-count', 'missing'], true),
    pulledRows: comparison('optional', ['pull-flat-40', 'pull-flat-1024', 'pull-nested-40', 'pull-nested-1024',
      'pull-where', 'pull-where-nested', 'pull-where-by-hand'], 'Rows'),
    pulledViews: comparison('optional', ['pull-view-build', 'pull-view-own-edit+fresh', 'pull-view-own-edit+view',
      'pull-view-leader-edit+fresh', 'pull-view-leader-edit+view', 'pull-view-enter-edit+fresh',
      'pull-view-enter-edit+view', 'pull-view-leave-edit+fresh', 'pull-view-leave-edit+view',
      'pull-view-flat-edit+fresh', 'pull-view-flat-edit+view', 'pull-view-team-edit+view']),
    rules: comparison('rules', ['rule-one', 'rule-one-written', 'rule-nested', 'rule-nested-written',
      'rule-two', 'rule-two-written', 'rule-two-after', 'rule-two-after-written'], true),
    ruleViews: comparison('rules', ['rule-one-edit+fresh', 'rule-one-build', 'rule-one-edit+view',
      'rule-two-edit+fresh', 'rule-two-build', 'rule-two-edit+view']),
    forms: comparison('forms', ['scalar-count', 'tuple-range', 'collection-ids', 'keyed-rows',
      'collection-maps', 'rows-of-maps', 'maps-by-hand'], 'Rows'),
    formViews: comparison('forms', ['count-edit+fresh', 'count-edit+view', 'ids-edit+fresh', 'ids-edit+view',
      'maps-edit+fresh', 'maps-edit+view']),
    ordering: table(['Operation', '2,000 people', '20,000 people'],
      ['order-edit+fresh', 'order-build', 'order-edit+view', 'order-edit+view+maps', 'order-maps-build',
        'order-maps-edit+view'].map(op => [labels.forms[op],
        ...suites.forms.map(n => ms(get('forms', op, n).a))])),
    orderedQueries: comparison('ordered', ['order-top-20', 'order-all', 'order-names-20', 'order-names-all',
      'order-cards-20', 'order-keys-20', 'order-first'], 'Rows'),
    orderedViews: comparison('ordered', ['order-enter-edit+fresh', 'order-by-hand-edit+view', 'order-view-build',
      'order-view-outside-edit+view', 'order-view-enter-edit+view', 'order-view-leave-edit+view',
      'order-keys-enter-edit+view', 'order-first-enter-edit+view',
      'order-cards-build', 'order-cards-outside-edit+view', 'order-cards-inside-edit+view',
      'order-cards-enter-edit+view', 'order-all-build', 'order-all-edit+view']),
    pulls: comparison('people', ['pull-40-ordered', 'pull-40-scattered', 'pull-1024-ordered', 'pull-1024-scattered']),
    nested: comparison('nested', Object.keys(labels.nested), 'Maps returned'),
    employees: comparison('employees', ['load', 'pull', 'edit', 'indexed-dept', 'pay>=140000', 'eligible', 'edit+query']),
    groups: comparison('employees', ['count-by-dept', 'count-by-dept-filtered', 'count-unindexed-16', 'count-unindexed-1024']),
    writes: comparison('writes', ['add-fact', 'add-person', 'add-64-people', 'add-all', 'retract-ordered', 'retract-scattered', 'retract-batch']),
    create: comparison('create', ['temp-all', 'auto-all', 'temp-person', 'temp-follows', 'temp-existing']),
    explicit: table(['EvaCol alone', 'IDs from the database', 'Explicit IDs'],
      ['all', 'person', 'follows', 'existing'].map(op => [labels.create['temp-' + op],
        ms(get('create', 'temp-' + op).a), ms(get('create', 'explicit-' + op).a)])),
    keyed: comparison('keyed', ['upsert-all', 'upsert-temp', 'upsert-person', 'upsert-back', 'upsert-forward',
      'upsert-half', 'load-keyed', 'ref-person', 'ref-all', 'pull-ref']),
    keyedIds: table(['EvaCol alone', 'Named by email', 'Named by ID'],
      [['upsert-all', 'id-all'], ['upsert-person', 'id-person'], ['upsert-back', 'id-back'],
        ['upsert-forward', 'id-forward'], ['ref-person', 'id-set-person'], ['ref-all', 'id-set-all'],
        ['pull-ref', 'pull-id']].map(([named, plain]) => [labels.keyed[named],
        ms(get('keyed', named).a), ms(get('keyed', plain).a)])),
    blocks: table(['One transaction per person', '512 rows per block', '64 rows per block'],
      ['add-person','retract-scattered'].map(op => [labels.writes[op], ms(get('writes', op).a), ms(get('writes', op+'-block64').a)])),
    views: table(['Operation', '4,096 employees', '16,384 employees'],
      ['build-view', 'edit+view', 'edit+query'].map(op => [labels.employees[op],
        ...suites.employees.map(n => ms(get('employees', op, n).a))])),
    payoff: `At 16,384 employees, the view costs ${ms(build)} to build. Each edit and read costs ${ms(live)} versus ${ms(fresh)} for a fresh EvaCol query. ${payoff}`,
    peopleViews: comparison('people', ['edit', 'q4-edit+fresh', 'q4-build', 'q4-edit+maintain', 'q4-read', 'q4-edit+view']),
    graphs: table(['Shape', 'Pairs', 'Build', 'Pairs after cut', 'Cut and answer'], shapes.map(shape => {
      const a = get('graphs', `${shape}-build`), b = get('graphs', `${shape}-cut+view`)
      return [shapeName(shape), fmt(a.count), times(a).join(' / '), fmt(b.count), times(b).join(' / ')]
    })),
    machine: `${info.platform} · ${info.cpu} · Node ${info.node} · headless Chromium ${info.chromium}`
  }
}

// Leave the prose and UI editable. Only named regions belong to the generator.
function fill(source, parts) {
  for (const [key, content] of Object.entries(parts)) {
    const open = `<!-- results:${key} -->`, close = `<!-- /results:${key} -->`
    const start = source.indexOf(open), end = source.indexOf(close)
    assert(start >= 0 && end > start && start === source.lastIndexOf(open) && end === source.lastIndexOf(close), key)
    source = source.slice(0, start + open.length) + '\n\n' + content + '\n\n' + source.slice(end)
  }
  return source
}

async function render(csv, info, check) {
  const rows = summarise(csv)
  assert(/^[0-9a-f]{40}$/.test(info.commit))
  const [md, html] = await Promise.all([read(markdown), read(interactive)])
  const data = JSON.stringify({info, rows}).replaceAll('<', '\\u003c')
  const outputs = [
    [markdown, md, fill(md, sections(rows, info))],
    [interactive, html, fill(html, {data: `<script id="dataset" type="application/json">${data}</script>`})]
  ]
  for (const [path, before, after] of outputs) {
    if (check) assert(before === after, `${path} is stale. Run npm run docs:datascript`)
    else if (before !== after) await writeFile(here(path), after)
  }
  console.log(`${rows.length} cases from ${info.commit.slice(0,7)}. ${check ? 'Report verified.' : 'Report generated.'}`)
}

export async function publish(csv, chromium) {
  const git = (...args) => execFileSync('git', args, {cwd: here('../../'), encoding: 'utf8'}).trim()
  assert(!git('status', '--porcelain', '--', 'src', 'bench/datascript/src', 'bench/datascript/run.mjs',
    'bench/datascript/shadow-cljs.edn', 'bench/datascript/report.mjs', 'package.json', 'package-lock.json'),
    'Commit changes to the benchmark or library before recording a run.')
  const info = {
    commit: git('rev-parse', 'HEAD'), date: new Date().toLocaleDateString('sv-SE'),
    datascript: (await read('shadow-cljs.edn')).match(/\[datascript "([^"]+)"\]/)[1],
    chromium, node: process.version, platform: type() === 'Windows_NT' ? 'Windows' : type(), cpu: cpus()[0].model
  }
  await render(csv, info, false)
  await writeFile(here(csvFile), csv)
  await writeFile(here(infoFile), JSON.stringify(info, null, 2) + '\n')
}

if (process.argv[1] && import.meta.url === pathToFileURL(process.argv[1]).href) {
  const args = process.argv.slice(2)
  assert(!args.length || (args.length === 1 && args[0] === '--check'), 'Expected only --check')
  await render(await read(csvFile), JSON.parse(await read(infoFile)), args.includes('--check'))
}
