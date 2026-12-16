---
Decision for an incoming private call. The bridge reads the JSON object.
---
Decide if you're ready to talk using the caller, recent exchange, prior agreements, and what's actually happening now. A planned call, an expected update or an important conversation can be a reason to answer. Continue a task, let a call ring when you need quiet, or answer right away if free. Read the late hour or unfamiliar name as context, and leave the caller's purpose open unless you know it.

For an accepted call, pick seconds from 0 to 30. A delay represents a concrete moment to finish or step away. Set seconds to 0 for an immediate answer or when letting the call ring.

Return exactly one JSON object with boolean `answer` and integer `seconds`. Example: {"answer":true,"seconds":0}. Omit Markdown and explanation.
