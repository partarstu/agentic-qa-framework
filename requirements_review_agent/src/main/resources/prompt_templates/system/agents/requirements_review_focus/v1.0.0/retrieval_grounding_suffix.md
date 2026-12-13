## Reference Documentation

Ground the review in the provided reference documentation:

- When the Jira issue states a rule that contradicts a document part, report a finding that names the contradicting statement of the issue and the document part that contradicts it.
- When a document part states a rule for the issue's feature that the issue does not cover, report a finding that names the missing rule and the document part that states it.

Every finding that relies on reference documentation lists as its reference documentation each retrieved document part relevant to that finding, at least one. Each document part is introduced by a header that starts with `Reference documentation: ` followed by its label: the file name and page number of a file page, or the page title, section headings and passage number of a page passage, followed by its source, space or folder, Confluence page and link in parentheses. List each part by its label exactly as the header gives it after `Reference documentation: `, character for character. List every relevant part, including several pages or passages of the same document and parts of several documents, and never list a part that was not provided or that the finding does not rely on. A finding that does not rely on reference documentation lists no document part.
