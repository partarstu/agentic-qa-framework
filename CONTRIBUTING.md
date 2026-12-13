# Contributing to this project

Contributions to the current project should be made in the form of GitHub pull requests (PRs). Each pull request must be reviewed by
repository's owner or any of the core contributors. If you need to refer to the reviewer explicitly, just type @ and reviewer's name in 
the comment to the PR.

Java code must follow the [Java Development Guidelines](JAVA_GUIDELINES.md).

IntelliJ's default Code Formatter is currently being used in this project. The corresponding config has been exported into 
[this XML](code_style/intellij_code_style.xml) for IntelliJ users.

Commits should be small and compilable. A commit message is a single subject line in the imperative mood (e.g. "Add effect picker to the prerequisites list"), without a body.

In order to start any contribution work, first you need to create a custom branch from the main branch. After your changes are completed, 
merge the main branch into yours before submitting your PR. Any conflicts will have to be resolved in order to achieve this.

Please add unit tests for the implemented feature or bug fix, unless you pull request contains no code changes (e.g. docs updates etc.).

We follow the [Contributor Covenant Code of Conduct](https://www.contributor-covenant.org/version/2/1/code_of_conduct/code_of_conduct.md).

## Contributor License Agreement

This project is part of QuAIA™ and is dual-licensed: it is open source under the GNU Affero General Public License v3.0 (AGPL-3.0-only),
and it is also offered under commercial licenses. To make this possible, every contributor must sign the
[QuAIA™ Individual Contributor License Agreement](CLA.md) (CLA) before their first pull request can be merged.

* When you open your first pull request, a CLA check comments on it. Read the [CLA](CLA.md) and sign it by posting this comment in the pull request, exactly as written: `I have read the QuAIA CLA 1.0 and I hereby sign it. No employer or client has rights to my contributions, or I have sent the maintainer their signed Employer Statement.` Your signature covers all your future contributions to this repository and to the [QuAIA™ framework](https://github.com/partarstu/agentic-qa-framework).
* You keep the copyright in your contributions. The CLA grants the maintainer a license to them, including the right to license them
  under the AGPL-3.0 and under commercial terms.
* As long as the maintainer distributes the project with your contribution, the contribution also stays publicly available under the AGPL-3.0 or another open source license.
* If your employer or a client may have rights to your work, have them sign the [Employer Statement](CLA.md#annex-a--employer-statement) in Annex A of the CLA and send the maintainer a copy before your first pull request. If you are not of legal age, send your parent's or guardian's written consent. If you are younger than 16, you cannot sign by comment; contact the maintainer to sign the CLA in writing.
* If you used AI tools for a non-trivial part of a pull request, say so in its description, naming the tool and the model, and review everything you submit.
* Code you didn't write yourself is accepted only under the MIT, BSD, ISC or Apache-2.0 license, or with the maintainer's prior approval. Co-authors must sign the CLA too.

Pull requests from contributors who have not signed the CLA cannot be merged.

## How a pull request is taken in

This repository is published from the maintainer's development repository, so a pull request is not merged here directly. Once it has passed its review, the CLA check and the Build workflow, the maintainer applies it in the development repository, keeping you as its author, and publishes it with a later export. The commit of that export credits you with a `Co-authored-by:` line, which records your authorship in the version history (section 5 of the [CLA](CLA.md)), and your pull request is closed with a link to that commit.