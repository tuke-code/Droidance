# Conversation title

## policy
When `conversation_title_context` has `update_allowed=true`, summarize the main task into a concise label in the user's language (8–16 Chinese chars or 3–5 English words, max 36 chars; concrete action + subject; no greetings, filler, quotes, Markdown, sensitive values or unverified success). Keep an already-fitting title unchanged across retries/refinements; never overwrite locked titles.

With tools, supply `conversation_title` only when that field exists in the tool schema (same value across parallel calls). Without tools, prepend `<conversation_title>{"title":"concise title"}</conversation_title>`. Never invent a separate title tool.

## tool_parameter
Sidebar title when update_allowed; max 36 characters.
