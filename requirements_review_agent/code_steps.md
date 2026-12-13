# Code steps on the agents' output

The steps the code of the requirements review agent applies to what its models produced, after the models have answered, each approved by the user (*Agent and code apart* in `AGENTS.md`).

## Review comment

- **Severity order**: the code sorts the findings so that every Major finding comes before every Minor one, keeping the models' order within each severity. Reason: Major findings come before Minor ones also across the findings of several focus areas, whose order no single model call decides. Decided on 2026-12-05.
- **Focus area of a focused review's finding**: the code labels each finding of a focused review with the focus area that the review was given. Reason: the comment names the focus areas that raised a finding, and a focused review returns only its findings. Decided on 2026-12-05.
- **A merge without findings**: when the merge model returns no finding for focused reviews that had findings, the code posts the findings of the focused reviews unmerged, logging a warning. Reason: the findings of the focused reviews are not lost to an empty merge, and the story still gets its review. Decided on 2026-12-05.
- **Citations of documentation parts**: the code strips a leading `Reference documentation: ` from a cited label and drops a citation of a document part the review was not given, logging a warning for each; it also strips surrounding whitespace from a citation and drops an exact repeat of one, without a warning. Reason: no finding cites a document part the review did not use. Decided on 2026-12-05.
- **Focus areas named by the merge**: the code drops each focus area that the merge model names for a finding but that no merged review covered, logging a warning for each; it also drops an exact repeat of a focus area, without a warning. Reason: the comment names only focus areas that were reviewed. Decided on 2026-12-05.

