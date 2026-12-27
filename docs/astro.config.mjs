import { defineConfig } from 'astro/config'
import { satteri } from '@astrojs/markdown-satteri'
import starlight from '@astrojs/starlight'

const site = 'https://day8.github.io'
const base = '/re-frame2-dataflow'

// Starlight drops .html from a site-relative sidebar link, so give the
// explainers in public/ their full address.
const explainer = file => `${site}${base}/explainer/${file}.html`

export default defineConfig({
  site,
  base,
  trailingSlash: 'always',
  outDir: '../out/site',
  markdown: {
    processor: satteri({
      features: {
        // ## Title { #id } keeps an anchor stable when its title is edited.
        attributes: true,
        // Quotes are syntax in the examples. Publish them as written.
        smartPunctuation: false,
      },
    }),
  },
  integrations: [
    starlight({
      title: 're-frame2-dataflow',
      description: 'An immutable, columnar EAV database for ClojureScript, with incremental Datalog views.',
      logo: { src: './src/assets/logo.svg' },
      favicon: '/favicon.svg',
      social: [
        { icon: 'github', label: 'GitHub', href: 'https://github.com/day8/re-frame2-dataflow' },
      ],
      customCss: ['./src/styles/custom.css'],
      expressiveCode: {
        shiki: { langAlias: { edn: 'clojure', cljs: 'clojure' } },
      },
      sidebar: [
        { slug: 'index', label: 'Home' },
        { slug: 'start', label: 'Install and run' },
        {
          label: 'The database',
          items: [
            { slug: 'eav', label: 'EAV and Datalog' },
            { slug: 'values', label: 'Database values' },
            { slug: 'pull', label: 'Pull' },
            { slug: 'queries', label: 'Datalog queries' },
            { slug: 'aggregates', label: 'Aggregates' },
          ],
        },
        {
          label: 'Storage and query execution',
          items: [
            { slug: 'about-indexes', label: 'Indexes in an EAV database' },
            { slug: 'storage', label: 'EV per A' },
            { slug: 'blocks', label: 'Blocks' },
            { slug: 'ea', label: 'The entity directory' },
            { slug: 'indexes', label: 'Reverse indexes' },
            { slug: 'execution', label: 'How a query runs' },
            { slug: 'simd', label: 'WebAssembly SIMD' },
            { link: explainer('columnar-eav'), label: 'Animated: rows to vectors' },
            { slug: 'novel', label: 'How novel is EV per A?' },
          ],
        },
        {
          label: 'Views',
          items: [
            { slug: 'views', label: 'Materialised views' },
            { slug: 'differential', label: 'How a view is maintained' },
            { slug: 'derive', label: 'Derived attributes' },
            { slug: 'recursion', label: 'Transitive closure' },
            { slug: 'playground', label: 'Browser playground' },
            { link: explainer('differential-dataflow'), label: 'Animated: a change in motion' },
          ],
        },
        {
          label: 're-frame2 (optional)',
          items: [
            { slug: 're-frame2', label: 'Live queries' },
          ],
        },
        {
          label: 'Performance',
          items: [
            { slug: 'datascript-benchmarks', label: 'DataScript benchmarks' },
            { slug: 'reverse-indexes', label: 'Reverse index benchmarks' },
            { slug: 'measurements', label: 'Measured costs' },
          ],
        },
        {
          label: 'Reference',
          items: [
            { slug: 'api', label: 'API reference' },
            { slug: 'datascript', label: 'Differences from DataScript' },
            { slug: 'testing', label: 'How Dataflow is tested' },
          ],
        },
      ],
    }),
  ],
})
