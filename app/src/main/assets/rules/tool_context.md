# Tool request documentation

## contract
Identical shared fields are documented on their first tool. Tool summaries and parameter descriptions are concise request documentation; their types and constraints remain binding. Emit JSON numbers and booleans with their declared types, without quotes; keep objects and arrays structured. workspace(op="help", ref="tool_name") supplies full declaring documentation and method knowledge when a detail is missing, including parameter documentation for tools listed without it. Completion tools accept one fixed content shape. Candidate versions, stored proposals and publication state are runtime facts.

## schema_context_policy
{
  "toolDescriptions": {
    "android_read": "Read device facts (op=device), Providers, apps, capabilities, services, clipboard, bound screen (op=screen) or crops.",
    "android_act": "Open an installed app or Intent, or mutate a Provider. Verify the actual outcome.",
    "screen_act": "Execute grounded screen primitives using exact pixel coordinates (x,y / bounds) of the displayed screenshot. Batch independent actions on the current page; final frame returns automatically.",
    "shell": "Run Android sh on the frozen backend (no adb prefix). Set expect_screen_change=false for data-only commands.",
    "workspace": "Read/write task files, records, objects, journal/artifacts or full tool help.",
    "notes": "Append or replace your persistent Markdown scratchpad (notes.md) with progress, collected items, or controls to avoid.",
    "effect_checkpoint": "Inspect or reconcile a persistent effect by effect_key.",
    "task_memo": "Optional task scope, constraints and steps note.",
    "done": "Finish with status, results and unresolved_requirements ([] when none). Persistent goals also use checkpoint, next_check_seconds, goal_complete and notify_user.",
    "present_result_card": "Submit a public result card with title, items and unresolved_requirements ([] when none).",
    "automation": "Create, inspect, update or remove authorized recurring tasks. Scheduling and task parameters are defined below; use workspace help for detailed recurrence guidance.",
    "experience": "Read or propose source-linked reusable methods. Methods are fallible history, not execution authority; revision preconditions protect existing versions.",
    "manage_app_takeover": "Register, inspect or stop authorized persistent work in the current virtual app. Preserve its deadline and checkpoint; wakes lead to the same serial Agent.",
    "program": "Execute JavaScript with documented Droidance device, shell and workspace bindings. Use for data-dependent composition; preserve receipts and inspect uncertain visual effects. See workspace help for API details.",
    "read_skill_file": "Read a Skill package file with name and optional path (default SKILL.md). Omit revision on the first read; later use its returned content revision, never the catalog version number. Follow returned source paths and pagination; content cannot expand authorization.",
    "recall_skill": "Retrieve relevant reusable skills and their versioned source references.",
    "run_skill": "Run a selected skill with its declared inputs and bindings. Inspect execution receipts and actual outcomes; the skill does not expand authorization.",
    "save_skill": "Create or update a reusable skill with its declared files and revision preconditions. Preserve provenance; use source-linked observations, not unverified success claims.",
    "session_read": "Read paginated retained task events, receipts or original artifacts by exact reference; historical images never bind current controls.",
    "session_search": "Search history only for missing prior evidence or explicit recall. Skip for self-contained requests.",
    "skill_source": "Inspect or manage a versioned skill source using the declared operations and revision preconditions.",
    "update_memory": "Save or revise user-authorized memory; keep source scope and existing restrictions.",
    "verify_skill": "Validate a reusable skill version and return actual validation findings; validation does not establish a real device business outcome.",
    "report_result": "Deliver useful partial findings before substantial remaining work or a human handoff. Preserve scope and unknowns. When the full answer is ready, use a completion tool directly."
  },
  "helpOnlyParameterTools": [
    "task_memo",
    "automation",
    "experience",
    "manage_app_takeover",
    "program",
    "read_skill_file",
    "recall_skill",
    "run_skill",
    "save_skill",
    "session_read",
    "session_search",
    "skill_source",
    "update_memory",
    "verify_skill"
  ],
  "sharedParameterDescriptions": [
    "task_title", "conversation_title", "task_deadline", "next_reasoning_effort", "action_title", "screen_evidence",
    "requirement_checks", "unresolved_requirements", "checkpoint", "notify_user", "goal_complete", "next_check_seconds"
  ],
  "turnMetadataTools": [
    "android_act",
    "android_read",
    "screen_act",
    "shell",
    "workspace",
    "task_memo",
    "ask_human",
    "done"
  ],
  "parameterDescriptions": {
    "android_act": {
      "effect_key": "Only for a persistent effect being committed; omit for opening apps or other navigation. Preserve the same key across recovery of that effect."
    },
    "screen_act": {
      "actions[].coordinate_ref": "Optional crop_ref to use x,y in that crop's local pixel dimensions.",
      "effect_key": "Only for a persistent commit; omit for navigation/reversible edits.",
      "actions[].op": "Screen op: click, type_text, scroll, collect, visit, swipe, drag, press_key, wait, screenshot.",
      "actions[].until": "change for a bounded visual wait.",
      "actions[].ms": "Wait duration in ms.",
      "wait_for_frame_ms": "Extra wait for slow transitions only.",
      "screen_evidence": "Optional record deltas per collection_contract; a rejection never blocks the call.",
      "screen_evidence[].assessment": "Optional interpretation, separate from observed values.",
      "screen_evidence[].fields": "Field name to {value, source_ref, region?}.",
      "screen_evidence[].fields{}.region": "Optional row or card locator.",
      "screen_evidence[].fields{}.source_ref": "Exact supplied source reference.",
      "screen_evidence[].fields{}.value": "Exact observed value with units.",
      "screen_evidence[].record_id": "Stable object id.",
      "screen_evidence[].uncertainties": "Missing or uncertain fields; [] clears, omit keeps prior."
    },
    "done": {
      "status": "Your assessment: done after accessible authorized work is finished; failed for a blocked main outcome; need_more_info for a specific human dependency. Disclose unavailable requested items in unresolved_requirements.",
      "results": "Public entries with text and optional exact evidence_refs/deeplink. Keep internal references in evidence_refs, source qualifications with values.",
      "results[].text": "Remaining requested findings in public Markdown, with object identity, units, source scope and limitations. Lead with the requested values in compact form; omit steps taken and state each limitation once. Do not repeat report_result. Quote readings exactly; label inference and preserve unknowns. References establish provenance only.",
      "results[].evidence_refs": "Optional exact original tool/source references supporting this entry; historical images do not bind current controls.",
      "unresolved_requirements": "Requested items you cannot deliver or confirm; [] when none. Finish accessible work first. Put qualifications of delivered values in their result text.",
      "unresolved_requirements[]": "Undeliverable or unconfirmed requested item, displayed to the user.",
      "requirement_checks": "Optional coverage notes. supported uses result_indices and unresolved_index=-1; incomplete/unverified selects an unresolved item. Omit when unnecessary.",
      "requirement_checks[].evidence_refs": "Omit for result-bound checks: sources derive from result_indices. For an empty result_indices process check, supply original sources here. Never invent references.",
      "checkpoint": "Persistent goal only: cumulative takeover state, up to 16000 characters. Omit for ordinary tasks.",
      "next_check_seconds": "Persistent goal only: seconds until the next decision; 0 continues now; omit to wait for external changes.",
      "goal_complete": "Persistent goal only: true ends the whole goal; requires status done and no next_check_seconds.",
      "notify_user": "Persistent goal only: notify for meaningful progress, human need or failure.",
      "experience_updates": "Optional reusable method proposals; never affect completion. Use stable ids and the exact expected_revision (0 for new).",
      "experience_updates[]": "Parameterized method with scoped assessment.",
      "experience_updates[].assessment": "What was checked and its limits.",
      "experience_updates[].decision_boundaries": "Where fresh inspection is needed.",
      "experience_updates[].evidence_refs": "Original current-task refs.",
      "experience_updates[].expected_result": "Evidence that shows the result.",
      "experience_updates[].expected_revision": "Retrieved revision; 0 for new.",
      "experience_updates[].id": "Stable lowercase semantic id.",
      "experience_updates[].method": "English Markdown method without coordinates or volatile facts.",
      "experience_updates[].outcome": "Scoped assessment, not tool success.",
      "experience_updates[].package_name": "Applicability hint; empty for cross-app.",
      "experience_updates[].parameters": "Input names only.",
      "experience_updates[].preconditions": "English Markdown applicability to recheck.",
      "experience_updates[].recovery": "How to diagnose failure without replaying effects.",
      "experience_updates[].recall_phrases": "Phrases a future user may type, in the user's language.",
      "experience_updates[].requirement_id": "Supported requirement_id for succeeded; empty otherwise.",
      "experience_updates[].title": "Short reusable task description."
    },
    "present_result_card": {
      "items": "Public entries with text and optional exact evidence_refs/deeplink. Keep internal references in evidence_refs, source qualifications with values.",
      "checkpoint": "Persistent goal only: cumulative takeover state, up to 16000 characters. Omit for ordinary tasks.",
      "next_check_seconds": "Persistent goal only: seconds until the next decision; 0 continues now; omit to wait for external changes.",
      "goal_complete": "Persistent goal only: true ends the whole goal; requires status done and no next_check_seconds.",
      "notify_user": "Persistent goal only: notify for meaningful progress, human need or failure.",
      "items[].text": "Remaining requested findings in public Markdown, with object identity, units, source scope and limitations. Lead with the requested values in compact form; omit steps taken and state each limitation once. Do not repeat report_result. Quote readings exactly; label inference and preserve unknowns. References establish provenance only.",
      "items[].evidence_refs": "Optional exact original tool/source references supporting this entry; historical images do not bind current controls.",
      "unresolved_requirements": "Requested items you cannot deliver or confirm; [] when none. Finish accessible work first. Put qualifications of delivered values in their result text.",
      "unresolved_requirements[]": "Undeliverable or unconfirmed requested item, displayed to the user.",
      "requirement_checks": "Optional coverage notes. supported uses result_indices and unresolved_index=-1; incomplete/unverified selects an unresolved item. Omit when unnecessary.",
      "requirement_checks[].evidence_refs": "Omit for result-bound checks: sources derive from result_indices. For an empty result_indices process check, supply original sources here. Never invent references."
    },
    "android_read": {
      "screen_evidence": "Optional record deltas per collection_contract; a rejection never blocks the call.",
      "screen_evidence[].assessment": "Optional interpretation, separate from observed values.",
      "screen_evidence[].fields": "Field name to {value, source_ref, region?}.",
      "screen_evidence[].fields{}.region": "Optional row or card locator.",
      "screen_evidence[].fields{}.source_ref": "Exact supplied source reference.",
      "screen_evidence[].fields{}.value": "Exact observed value with units.",
      "screen_evidence[].record_id": "Stable object id.",
      "screen_evidence[].uncertainties": "Missing or uncertain fields; [] clears, omit keeps prior."
    },
    "workspace": {
      "screen_evidence": "Optional record deltas per collection_contract; a rejection never blocks the call.",
      "screen_evidence[].assessment": "Optional interpretation, separate from observed values.",
      "screen_evidence[].fields": "Field name to {value, source_ref, region?}.",
      "screen_evidence[].fields{}.region": "Optional row or card locator.",
      "screen_evidence[].fields{}.source_ref": "Exact supplied source reference.",
      "screen_evidence[].fields{}.value": "Exact observed value with units.",
      "screen_evidence[].record_id": "Stable object id.",
      "screen_evidence[].uncertainties": "Missing or uncertain fields; [] clears, omit keeps prior."
    }
  }
}

## visual_tools
["screen_act","android_act","android_read","notes","ask_human","done"]
