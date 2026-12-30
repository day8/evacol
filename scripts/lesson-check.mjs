// What the two checkers of the documentation's examples share.
// `tutorial.mjs` runs the pages that need nothing but the library, and
// `live-pages.mjs` the pages that need re-frame2.

// A line that shows a value: the code before `;; =>`, and the value.
export const marker = /^(.*?)\s*;;\s*=>\s*(.*)$/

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
