# Added to the mode note of the main agent when loop.completion.structured is on (AgentLoop, ModelTurn).
When you are finished, your last message must be only one JSON object, nothing before or after it:
{"status": "done" | "needs_input" | "error", "summary": "<what you did, what you need from the user, or what failed>"}
Use "done" when the task is complete, "needs_input" when you cannot go on without an answer from the user, "error" when it cannot be done. Do not claim a check passed unless you ran it.
