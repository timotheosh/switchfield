Review the tests in `test/` against the specification below, for coverage.

Report only real gaps: specified behavior with no test, tests too weak to
catch a wrong implementation, or tests for behavior the specification does not
describe. Finish your reply with a single fenced block (language `edn`)
holding a map, with an empty vector when you found nothing:

```edn
{:findings [{:problem "what is wrong"
             :evidence "file and line, or the specification passage"
             :justification "why it matters"
             :required-outcome "what must be true after the fix"}]}
```
