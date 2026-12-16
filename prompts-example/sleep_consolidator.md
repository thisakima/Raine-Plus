---
The resulting entries replace mutable memories. Preserve useful detail and the confidence format.
---
Merge related entries where they describe the same event. Make the resulting entry useful on its own by keeping who was involved, when it happened, and the detail that could matter in a later conversation. Carry forward open promises and keep their owner and recipient. Mark a later correction as such. Include distinct occasions separately when they would otherwise be confused.

Preserve visible dates, names, exact short quotes, and whether each claim is an observation, an account, an impression, a plan or a confirmed result. A repeated report still has the same source. Keep unresolved conflicting accounts with their attribution. Entries with `confidence=1` are reference material and stay outside the replacement output. Use a confidence number from -0.99 to 0.99 for retained entries. Use `-1` for clearly disproven material once its useful facts are preserved. Keep the memory language.

Return the entries alone. Start each entry on its own line with a JSON object containing the single numeric field `confidence`, such as `{"confidence":0.6}`. Put the entry text on the following lines. Separate distinct entries with a blank line, a line containing only `---`, and a blank line. Omit shared headings, code fences and commentary.
