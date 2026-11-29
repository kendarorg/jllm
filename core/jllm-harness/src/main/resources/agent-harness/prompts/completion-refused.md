# Appended as a user message when the final answer is not a valid completion result (ModelTurn).
# {attempt} and {max} are the re-emit attempt and the attempts allowed.
[harness: invalid result] Your final message is not a valid result ({attempt}/{max}). Reply again with only one JSON object: {"status": "done" | "needs_input" | "error", "summary": "<text>"}. The status must be one of those three words and the summary must not be empty.
