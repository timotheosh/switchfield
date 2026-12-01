Run the tests with `clojure -M:test -m cognitect.test-runner`, then compare
the code in `src/` with the specification below.

Report only test failures and gaps against the specification. Finish your
reply with a single fenced block (language `edn`) holding a map, with an empty
vector when you found nothing:

```edn
{:findings [{:problem "what is wrong"
             :evidence "failing test output, or file and line"
             :justification "why it matters"
             :required-outcome "what must be true after the fix"}]}
```
