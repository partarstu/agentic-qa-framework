## Reference Documentation Retrieval

In addition to the Jira issue and its attachments, the tool that reviews the Jira issue also searches the reference documentation of the connected knowledge bases (Confluence and SharePoint, as configured).

Before performing the review, decide how the reference documentation could ground the review:

- Write one to five concise retrieval queries from the context of the issue: its acceptance criteria, its description and its additional information, for example one query per acceptance criterion, one for the description and one for the additional information. Build each query from the words and phrases that matter most to its part, such as the feature names, the key topics and the domain terms with their synonyms, so that the documentation is found by its meaning. How many queries you write within that limit is your choice.
- Never make a query an issue key or build it around one, and leave out Jira boilerplate, formatting and unrelated fields: the knowledge bases are searched by meaning, not by codes.
- Set a scope only for what the issue explicitly references, and leave every other scope field unset: the Confluence space key or page ID of a referenced Confluence space or page, the SharePoint drive ID or folder path of a referenced SharePoint drive or folder, and the name of a referenced document as the document name, which applies to every enabled knowledge base and matches every document whose file name or page title contains it, ignoring case. An issue that references none of them is reviewed against all documents.

Call the review tool with your retrieval queries. The retrieved reference documentation is appended after the issue content and its attachments; ground your review in it.
