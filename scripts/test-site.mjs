// Serve the build at its actual project prefix without relying on a live site.
import assert from 'node:assert/strict'
import {readdir} from 'node:fs/promises'
import {fileURLToPath} from 'node:url'
import {chromium} from 'playwright'
import {ceiling, oversize, sizes} from './page-size.mjs'

const root = new URL('../out/site/', import.meta.url)
const base = new URL('https://day8.github.io/evacol/')
// The site of EvaCol Rules has the same origin and is another site, so a link
// to it is not an internal link.
const rulesSite = 'https://day8.github.io/evacol-rules/'
const docs = await readdir(new URL('../docs/', import.meta.url))

// A page past the ceiling on its size fails the check before a browser opens.
const measured = await sizes()
const tooLong = oversize(measured)
if (tooLong.length) {
  console.error(tooLong.join('\n\n'))
  console.error('\nFAIL the size of the pages is not as the check requires in ' +
    tooLong.length + (tooLong.length === 1 ? ' place' : ' places'))
  process.exit(1)
}

async function checkLesson(page) {
  const facts = page.locator('#staff .ec-fact code')
  assert.deepEqual(await facts.allTextContents(), ['102', ':salary', '95000'])
  await page.getByRole('button', {name: 'Department for employee 103, Sales'}).click()
  assert.deepEqual(await facts.allTextContents(), ['103', ':dept', ':sales'])
  await page.getByRole('button', {name: 'Name for employee 101, Maya'}).press('Enter')
  assert.deepEqual(await facts.allTextContents(), ['101', ':name', '"Maya"'])
  assert.equal(await page.locator('#staff [aria-pressed=true]').count(), 1)

  const lab = id => page.locator('#' + id)
  const result = id => lab(id).locator('samp').innerText()
  const reset = id => lab(id).getByRole('button', {name: 'Reset'}).click()
  const values = id => lab(id).locator('tbody').evaluateAll(bodies =>
    bodies.map(body => Array.from(body.rows, row => Array.from(row.cells, td => td.textContent))))

  assert.equal(await result('pay'), '#{[95000]}')
  await page.getByRole('button', {name: 'Try 103'}).click()
  assert.equal(await result('pay'), '#{[105000]}')

  assert.equal(await lab('engineers').locator('strong').innerText(), '2 rows')
  await page.getByRole('button', {name: 'Try :sales'}).click()
  assert.equal(await result('engineers'), '#{[103]}')

  await lab('names').locator('summary').click()
  await lab('names').locator('tbody').first().waitFor()
  assert.deepEqual(await values('names'), [
    [['101'], ['102']], [['101', '"Maya"'], ['102', '"Bob"']],
  ])
  await page.getByRole('button', {name: 'Try ?other'}).click()
  assert.match(await result('names'), /\[102 "Nora"\]/)
  const pairs = (await values('names'))[1]
  assert.equal(pairs.length, 6)
  assert.deepEqual(pairs[5], ['102', '103', '"Nora"'])
  await reset('names')
  assert.equal((await values('names'))[1].length, 2)
  assert.equal(await result('pay'), '#{[105000]}')

  const editor = page.getByLabel('Find qualifying engineers')
  const original = await editor.inputValue()
  const counts = async () => (await values('live-query')).map(rows => rows.length)
  await lab('live-query').locator('summary').click()
  await lab('live-query').locator('tbody').first().waitFor()
  assert.deepEqual(await counts(), [2, 2, 1, 1])
  assert.equal(await result('live-query'), '#{[101 "Maya"]}')
  await page.getByRole('button', {name: 'Try 95000'}).click()
  assert.deepEqual(await counts(), [2, 2, 2, 2])
  const lower = await editor.inputValue()
  await editor.fill(lower.replace('?e ?name', '?e ?name ?pay'))
  assert.match(await result('live-query'), /\[102 "Bob" 95000\]/)
  await editor.fill(lower.replace('>=', '>'))
  assert.equal(await result('live-query'), '#{[101 "Maya"]}')
  await editor.fill(original.replace(':engineering', ':sales'))
  assert.equal(await result('live-query'), '#{[103 "Nora"]}')
  await editor.fill(original.replace('100000', '125000'))
  assert.equal(await result('live-query'), '#{}')
  // A section after :where holds no clause, and the scalar form gives a value and no rows.
  await editor.fill(original.slice(0, -1) + ' :order-by ?name :limit 1]')
  assert.equal(await result('live-query'), '[[101 "Maya"]]')
  assert.deepEqual(await counts(), [2, 2, 1, 1])
  await editor.fill('[:find ?e . :where [?e :name "Maya"]]')
  assert.equal(await result('live-query'), '101')
  assert.equal(await lab('live-query').locator('strong').innerText(), '1 row')
  const tooMany = '[:find ?e :where ' + '[?e :name ?name] '.repeat(7) + ']'
  for (const bad of [original.slice(0, -1), original + ' []', original.replace(':dept', ':unknown'),
                     original.replace('?e ?name', '?e ?oops'), tooMany]) {
    await editor.fill(bad)
    assert.equal(await editor.getAttribute('aria-invalid'), 'true')
    assert.ok((await result('live-query')).length > 0)
    assert.doesNotMatch(await result('live-query'), /^#\{/)
    assert.equal(await lab('live-query').locator('details').isVisible(), false)
  }
  await reset('live-query')
  assert.equal(await editor.inputValue(), original)
  assert.equal(await editor.getAttribute('aria-invalid'), null)
  assert.deepEqual(await counts(), [2, 2, 1, 1])

  assert.equal(await lab('skills').locator('strong').innerText(), '3 rows')
  await page.getByRole('button', {name: 'Skills only'}).click()
  assert.equal(await lab('skills').locator('strong').innerText(), '2 rows')
  assert.match(await result('skills'), /\[:sql\]/)
  assert.match(await result('skills'), /\[:python\]/)

  const manager = page.getByLabel('Look up a manager')
  const solution = '[:find ?employee ?manager :where [?e :name ?employee] ' +
                   '[?e :manager ?boss] [?boss :name ?manager]]'
  await manager.fill(solution.replace('?boss :name', '?e :name'))
  assert.match(await lab('managers').locator('.ec-answer').innerText(), /own name/)
  await manager.fill(solution.replace('?employee ?manager', '?manager ?employee'))
  assert.match(await lab('managers').locator('.ec-answer').innerText(), /Swap/)
  await manager.fill(solution)
  assert.match(await result('managers'), /\["Bob" "Maya"\]/)
  assert.match(await result('managers'), /\["Nora" "Bob"\]/)
  await manager.fill(solution.replace(':where', ':where [?e :skill :sql]'))
  assert.equal(await result('managers'), '#{["Bob" "Maya"]}')
}

async function checkIndexOrders(page) {
  const demo = page.locator('#index-orders')
  for (const [order, keys] of [
    ['eav', [['102'], ['102']]],
    ['aev', [[':salary'], [':salary'], [':salary']]],
    ['ave', [[':salary', '95000']]],
  ]) {
    await demo.locator('input[value="' + order + '"]').check()
    const table = demo.getByRole('table')
    assert.equal(await table.count(), 1)
    const headings = await table.getByRole('columnheader').allTextContents()
    assert.equal(headings.map(h => h[0]).join('').toLowerCase(), order)
    const matches = await table.locator('tbody tr:has(strong)').evaluateAll(rows =>
      rows.map(row => Array.from(row.querySelectorAll('strong'), cell => cell.textContent)))
    assert.deepEqual(matches, keys)
  }
}

// Visit every step and option of an animated explainer. A script error in
// any of them is collected as a page error.
async function checkExplainer(page, expected) {
  const steps = await page.locator('#rail .dot').count()
  let seen = ''
  assert.ok(steps > 10)
  for (let step = 1; step <= steps; step++) {
    assert.equal(await page.locator('#count').innerText(), step + ' / ' + steps)
    for (const option of await page.locator('#ui .seg').all()) await option.click()
    assert.ok(await page.locator('#stage .n').count())
    seen += await page.locator('#stage').textContent()
    if (step < steps) await page.keyboard.press('ArrowRight')
  }
  assert.ok(seen.includes(expected), 'explainer never showed ' + expected)
}

const browser = await chromium.launch()
try {
  const page = await browser.newPage()
  page.setDefaultTimeout(5000)
  const errors = []
  const ids = new Map()
  const links = []
  let collapsedCode = 0
  const checkIcon = () => page.evaluate(async () => {
    const image = new Image()
    image.src = document.querySelector('link[rel~="icon"]').href
    await image.decode()
  })
  page.on('pageerror', error => errors.push(error.message))
  await page.route('**/*', async route => {
    const url = new URL(route.request().url())
    if (!url.href.startsWith(base.href)) return route.abort()
    const path = url.pathname.slice(base.pathname.length)
    const file = new URL(url.pathname.endsWith('/') ? path + 'index.html' : path, root)
    if (!file.href.startsWith(root.href)) return route.abort()
    try {
      await route.fulfill({path: fileURLToPath(file)})
    } catch {
      errors.push('Missing file ' + path)
      await route.abort()
    }
  })

  const pages = docs.filter(name => name.endsWith('.md')).map(name => ({
    name, url: new URL(name === 'index.md' ? '' : name.slice(0, -3) + '/', base),
  }))
  for (const {name, url} of pages) {
    await page.goto(url.href)
    await checkIcon()
    await page.locator('article h1').first().waitFor()
    await page.locator('article img').evaluateAll(images => Promise.all(images.map(img => img.decode())))
    ids.set(url.pathname, new Set(await page.locator('[id]').evaluateAll(els => els.map(e => e.id))))
    const hrefs = await page.locator('a[href]').evaluateAll(els => els.map(e => e.href))
    for (const href of hrefs) {
      if (href.startsWith(base.origin + '/') && !href.startsWith(rulesSite)) links.push([name, new URL(href)])
    }
    if (name === 'eav.md') await checkLesson(page)
    if (name === 'about-indexes.md') await checkIndexOrders(page)
    collapsedCode += await page.locator('details pre').count()
  }
  assert.ok(collapsedCode, 'no page holds a collapsed block with code')
  // These pages used to have their own URLs.
  for (const [oldPath, newPath] of [
    ['tour/', 'storage/'],
    ['tour/#why-keep-facts-in-several-orders', 'about-indexes/#why-keep-facts-in-several-orders'],
    ['tour/#what-does-vectorisation-buy-us', 'simd/#what-does-vectorisation-buy-us'],
    ['performance/', 'measurements/#when-a-view-pays-off'],
  ]) {
    const target = new URL(newPath, base)
    await page.goto(new URL(oldPath, base).href)
    await page.waitForURL(target.href)
    if (target.hash) await page.locator(target.hash).waitFor()
  }
  for (const [path, selector, expected] of [
    ['try/', '#query-open'], ['compare/', 'tbody tr'],
    ['explainer/columnar-eav.html', '#stage .n', '#{[101 "Maya"]}'],
    ['explainer/differential-dataflow.html', '#stage .n', '[0 2 0 0]'],
  ]) {
    const url = new URL(path, base)
    await page.goto(url.href)
    await checkIcon()
    await page.locator(selector).first().waitFor()
    if (expected) await checkExplainer(page, expected)
    ids.set(url.pathname, new Set())
  }
  for (const [name, url] of links) {
    const target = ids.get(url.pathname)
    if (!target || (url.hash && !target.has(decodeURIComponent(url.hash.slice(1))))) {
      errors.push(name + ' links to ' + url.href)
    }
  }

  // A click on a link inside the site swaps the content of the page and loads
  // nothing, so the lesson has to start again each time its page is swapped
  // in. An explainer is a page of its own outside the theme, and loads in full.
  //
  // An explainer puts its step after a # in the address as soon as it starts,
  // which can be before the click returns. So the address that a click has
  // to reach is compared without what follows a #.
  let loads = 0
  const click = async (label, path) => {
    const target = new URL(path, base).href
    await page.locator('.md-sidebar--primary a.md-nav__link', {hasText: new RegExp('^\\s*' + label + '\\s*$')}).first().click()
    try {
      await page.waitForURL(url => url.href.split('#')[0] === target)
    } catch (cause) {
      throw new Error('A click on "' + label + '" did not reach ' + path + ' and left the page at ' + page.url(), {cause})
    }
  }
  await page.goto(base.href, {waitUntil: 'networkidle'})
  page.on('load', () => loads++)
  for (const [label, path] of [['EAV and Datalog', 'eav/'], ['Install and run', 'start/'], ['EAV and Datalog', 'eav/']]) {
    await click(label, path)
    if (path === 'eav/') {
      await page.locator('#pay samp').waitFor()
      await checkLesson(page)
    }
  }
  assert.equal(loads, 0, 'a click in the sidebar loaded a page in full')
  await page.goto(new URL('block-values/', base).href, {waitUntil: 'networkidle'})
  const full = page.waitForEvent('load')
  full.catch(() => {})
  await click('Animated explainer', 'explainer/columnar-eav.html')
  await full

  await page.goto(base.href)
  const sidebar = await page.locator('.md-nav--primary a[href]').evaluateAll(
    els => els.map(a => a.href))
  for (const {name, url} of pages) {
    assert.ok(sidebar.includes(url.href), name + ' is missing from the sidebar')
  }
  await page.locator('.md-search__button').click()
  await page.locator('input[name=search]').fill('SIMD')
  await page.getByRole('option').filter({hasText: /SIMD/i}).first().waitFor()
  assert.deepEqual([...new Set(errors)], [])
  console.log('Checked', ids.size, 'pages,', links.length, 'internal links and site search,',
    'and the size of', measured.length, 'pages against a ceiling of', ceiling.lines,
    'lines and', ceiling.sections, 'sections')
} finally {
  await browser.close()
}
