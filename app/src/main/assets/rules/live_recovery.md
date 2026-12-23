# Live replay protection

## guarded_operations
["click","type_text"]

## feedback
The previous input reached the device and the sampled view still looks unchanged. The replay was withheld. Inspect the current frame and the earlier receipt. Preserve completed steps, skip delivered prefixes and continue only from a grounded next step. If the effect remains uncertain, verify it before continuing. Delivery alone does not establish success.

## route
Two similar sequences of delivered taps returned to this view. The next tap would repeat the same entry and was withheld. Compare the earlier observations with the current control state. Preserve verified effects, skip completed steps and use a distinct grounded method for what remains. Do not replay the route with coordinate nudges or waits. If no safe alternative exists, report supported findings and the remaining blocker.

## scroll
Prefer batch `screen_act(actions=[{"op":"collect","direction":"down","amount":"large","speed":"fast","pages":4..6}])` to capture remaining pages first, then summarize all returned screenshots together instead of single-step scrolling and per-page notes. Use overlap to avoid gaps and duplicates, continue in one direction, and revisit only for a specific missing item; save a short anchor in `notes` only when splitting across separate batches.

## scroll_recovery
A further direction reversal was withheld. Reconcile the current view with saved findings and recent observation references. Finish if covered. Otherwise retain the missing item and last confirmed position, then use a targeted read or one grounded move. Avoid replaying the traversal.

## tap_recurrence
Several taps reached the same area. Controls may differ across pages. Check the current state and save a concise checkpoint of established facts and the specific remaining gap. Do not reopen or reapply settings merely to gain confidence. For ambiguous effects, inspect retained evidence once, continue from supported facts with explicit uncertainty or report the blocker.

## tap_detail
This is a magnified detail of the following current screen. All points refer to that full screen. Never use detail-local coordinates or a coordinate_ref for this detail. Delivery was recorded but little visual change was detected. Check the current state before acting. A possible label center is a geometric hint only. Read the label and verify the intended control, including authorization, before choosing any action. Avoid blank padding and the system gesture strip. Do not repeat uncertain actions or nudge coordinates to bypass a guard.
