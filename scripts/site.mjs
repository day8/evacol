// Put the pages and the script that other builds make into the site's public
// folder. Astro serves and publishes everything in it unchanged.
import { copyFile, mkdir, readFile, writeFile } from 'node:fs/promises'

const root = new URL('../', import.meta.url)
const site = new URL('docs/public/', root)

await mkdir(new URL('assets/', site), {recursive: true})
await copyFile(new URL('out/lesson/query.js', root), new URL('assets/lesson.js', site))

// Embed the site's tab icon so each standalone page still works offline.
const svg = await readFile(new URL('favicon.svg', site), 'base64')
const icon = `<link rel="icon" href="data:image/svg+xml;base64,${svg}">`

for (const [path, source] of [
  ['try', 'out/re-frame2-dataflow.html'],
  ['compare', 'bench/datascript/comparison.html'],
]) {
  const dir = new URL(path + '/', site)
  await mkdir(dir, {recursive: true})
  const html = await readFile(new URL(source, root), 'utf8')
  await writeFile(new URL('index.html', dir), html.replace('</head>', icon + '</head>'))
}
