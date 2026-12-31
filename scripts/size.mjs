import assert from 'node:assert/strict'
import { readFile } from 'node:fs/promises'
import { brotliCompressSync, constants, gzipSync } from 'node:zlib'
import { chromium } from 'playwright'

// One advanced browser module per build. Measure its exact bytes, including
// the shared re-frame2 app. The test harness and source maps are excluded.
const dir = new URL('../integration/.shadow-cljs/size/', import.meta.url)
// live-only is the live build compiled with evacol.live/live-only set.
const variants = ['base', 'query', 'live', 'live-only']

async function exercise(browser, variant, bundle) {
  const page = await browser.newPage()
  try {
    const errors = []
    page.on('pageerror', e => errors.push(e.message))
    page.on('console', m => { if (m.type() === 'error') errors.push(m.text()) })
    page.setDefaultTimeout(5000)
    await page.context().setOffline(true)
    await page.setContent('<input id="name"><input id="salary" type="number">' +
      '<button id="apply">Update</button><output id="result"></output>')
    await page.fill('#name', 'Maya')
    await page.addScriptTag({content: bundle.toString('utf8')})
    const check = async expected => {
      const actual = await page.textContent('#result')
      assert.deepEqual(errors, [], variant + ' browser errors')
      assert.equal(actual, expected, variant + ' subscription')
    }
    await check('Eli')
    for (const [salary, expected] of [
      [100000, 'Maya,Eli'], [125000, 'Maya,Eli'], [99999, 'Eli'], [100001, 'Maya,Eli']
    ]) {
      await page.fill('#salary', String(salary))
      await page.click('#apply')
      await check(expected)
    }
  } finally {
    await page.close()
  }
}

function sizes(bundle) {
  const params = { [constants.BROTLI_PARAM_QUALITY]: 11 }
  return [
    bundle.length,
    gzipSync(bundle, {level: 9}).length,
    brotliCompressSync(bundle, {params}).length
  ]
}

const browser = await chromium.launch()
const rows = []
try {
  for (const variant of variants) {
    const bundle = await readFile(new URL(variant + '/main.js', dir))
    await exercise(browser, variant, bundle)
    rows.push(sizes(bundle))
  }
} finally {
  await browser.close()
}

console.log('Four browser checks passed. JavaScript bytes, Node ' + process.version)
console.log('build,raw,gzip9,brotli11')
variants.forEach((variant, i) => console.log([variant, ...rows[i]].join(',')))
for (const [i, j] of [[1, 0], [2, 0], [2, 1], [3, 2]]) {
  const delta = rows[i].map((n, k) => n - rows[j][k])
  console.log([variants[i] + ' minus ' + variants[j], ...delta].join(','))
}
// The option takes the fresh query engine out of the live build, which is
// more than 20,000 bytes of it. A reference that brings the engine back
// leaves the two builds the same size.
assert.ok(rows[2][0] - rows[3][0] > 10000,
  'the live-only build carries the fresh query engine: it is not 10,000 bytes smaller than the live build')
