# Code steps on the agents' output

The steps the code of the test case design agent applies to what its models produced, after the models have answered, each approved by the user (*Agent and code apart* in `AGENTS.md`).

## Test cases

- **Criteria in the objective**: when a test case is saved, the code appends to the summary the model wrote the acceptance criteria the test case verifies, one line each with its ID and full text (`AC-<n>: <text>`, `Derived acceptance criterion AC-<n>: <text>` for derived criteria), or their IDs alone with a note when the texts would exceed the objective's limit of 32,767 characters. Reason: the published test case shows the IDs and full text of the criteria it verifies. Decided on 2026-12-05.


## Review findings

- **Findings of the review of one test case**: the code drops each finding of the review of a single test case whose action is to add a test case, delete a test case or remove duplicate steps, and keeps every other finding as one of the reviewed test case alone, owned by it and naming no related test case; it logs a warning for each dropped finding and for each finding whose owner or related test cases it changes. Reason: the review of one test case reports only findings that change that test case, while coverage gaps, duplicate coverage and unneeded test cases belong to the review of the whole set. Decided on 2026-12-05.
- **Deletions that would lose coverage**: the fix does not apply a deletion of the whole-set review that would delete the last test case of the set, or a duplicate together with the test case that covers it (a test case whose covering test case is deleted, or one that covers a deleted test case, whichever comes second, in this fix or an earlier one); a second deletion of a test case already deleted is ignored; the finding stays open as a finding of its test case, which keeps it in the next round and publishes it with the test case, and the code logs a warning for each. A deletion because an existing test case of the project fully covers a test case is always applied, and these deletions are applied first, so a design can end without test cases. Reason: deleted test cases are kept so that no coverage is lost: a deletion within the set that would remove every test case, or both a duplicate and the test case that covers it, is not applied, while a deletion because an existing test case fully covers a test case always is. Decided on 2026-12-06.
- **No restore of a test case that an existing one covers**: the code refuses a whole-set review that names, for a restore, a test case it deleted because an existing test case of the project fully covers it, and asks the review again. Reason: a test case deleted because an existing test case fully covers it is never restored, and a review answer that names one is not accepted. Decided on 2026-12-06.

## Review comments

- **Severity order**: the code lists the findings of a test case's review comment most severe first. Reason: the review comment shows a test case's findings most severe first. Decided on 2026-12-05.

