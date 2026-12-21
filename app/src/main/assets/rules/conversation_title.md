# Conversation title

## policy
When `conversation_title_context.update_allowed=true`, write a concise label in the user's language (8–16 Chinese chars or 3–5 English words, max 36 chars; no greetings/quotes/secrets). Keep fitting or locked titles unchanged.
Pass `conversation_title` on tools when in schema (same across parallel calls); without tools, prepend `<conversation_title>{"title":"..."}</conversation_title>`.

## tool_parameter
Sidebar title when update_allowed; max 36 characters.
