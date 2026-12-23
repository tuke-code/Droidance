# Model context message templates

## task_entry
Follow the current request and user corrections. On the first action round, write one brief public opening sentence summarizing your overall plan alongside the first tool call(s), and pair a short public `task_memo` for multi-stage work. For multi-page list/preview collection, batch-capture pages first with `collect` and summarize all screenshots together instead of reading or recording one page at a time. Update stages from observed outcomes. Retain useful findings, changed constraints and blockers across views. Finish when the requested result is supported.

## recent_tool_feedback_limit
8

## additional_context
Additional context

## preloaded_screen
Preloaded current Android ScreenState:

## raw_observation_reference
Frame ref: {observationId} (retained; citing it is optional).

## current_screenshot
Current full-bleed Android screenshot (`current_screen=true`). Batch independent visible actions on this page in one `screen_act` call.

## retained_findings
These are source-linked observations previously written by this Agent. They preserve task memory across views, but may be mistaken or describe an earlier screen. Use the current frame for the next action and retrieve original sources when a value or conclusion needs verification. Source binding establishes provenance, not correctness.

## current_screen_state
This message carries the latest Android UI ScreenState.

## frame_dimensions
Native screenshot resolution: {width}x{height} pixels (display metadata only).

## action_coordinates
Use normalized integer coordinates in 0..1000 (x: 0 left to 1000 right, y: 0 top to 1000 bottom) on the full-bleed screenshot—never use raw pixel dimensions. For tiny targets only, crop and click using `coordinate_ref` with 0..1000 within that crop—never convert back manually.

## cropped_frame
Use x and y directly in 0..1000 within this cropped image; device offset is applied automatically.

## structured_mode
Perception mode: structured screen state.

## missing_screen_state_entry
No target app screen is attached yet because Droidance is in the foreground. Do NOT call android_read(op="screen") first—if the task targets an Android app, open it directly with android_act(op="open", app_name=...) on step 1.

## screen_unchanged_frame
The current screen is byte-identical to the previous-round screenshot. No duplicate image is attached; the frame fingerprint and screen state below refer to that same frame.

## current_vision_pure_vlm
Pure VLM mode. Output normalized 0..1000 integer coordinates directly from the screenshot.

## last_tap_crosshair
Last tap landed at the hollow red crosshair (x={x}, y={y} in 0..1000). If it missed your target, adjust x/y relative to the crosshair.
