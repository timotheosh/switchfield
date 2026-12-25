(ns selfdidactic.plugins.fake-argv
  "Test plugin that delivers the prompt inside the argv.")

(defn build-command [harness _agent prompt]
  {:argv [(:command harness) prompt]})
