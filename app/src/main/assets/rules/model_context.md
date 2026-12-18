# Model context message templates

## task_entry
Act on the original request and explicit updates. Ordinary text during execution is a brief live status. Use report_result for useful partial results before substantial remaining work or a human handoff. When the full answer is ready, submit it directly with done or present_result_card. Follow batch_contract for screen actions and collection_contract for findings across views.

The latest message carries the current frame, runtime facts and working state; older images are historical and user instructions remain authoritative. Judge progress from the requested fields or target state, not from delivery or changed pixels. Request another observation only for a relevant changed state, an unread required value or conflicting evidence. Preserve completed batch effects and choose only remaining work.

## recent_tool_feedback_limit
8

## additional_context
Additional context

## preloaded_screen
Preloaded current Android ScreenState:

## raw_observation_reference
Frame reference: {observationId}. The runtime retains this original image for later retrieval. Cite it when useful or requested; copying its reference is not a prerequisite for navigation or completion.

## current_screenshot
Current Android UI screenshot wrapped in a 0..1000 coordinate ruler border. Only this frame binds controls. Batch independent visible actions on this page in one screen_act call; stop before unseen overlays, menus or submission checks.

## retained_findings
These are source-linked observations previously written by this Agent. They preserve task memory across views, but may be mistaken or describe an earlier screen. Use the current frame for the next action and retrieve original sources when a value or conclusion needs verification. Source binding establishes provenance, not correctness.

## current_screen_state
This message carries the latest Android UI ScreenState.

## frame_dimensions
Current image coordinate ruler: 0..1000 (x left-to-right, y top-to-bottom).

## action_coordinates
All screen_act coordinates (click, visit, type_text, scroll/drag regions, swipe, crop) use the 0..1000 scale printed on the outer ruler border (x: 0 left to 1000 right; y: 0 top to 1000 bottom; faint dashed grid every 100). Read the exact tick on the nearest edge ruler aligned with the target's center—check controls directly above and below. For tiny or crowded icons, use android_read(op="crop") and read its 0..1000 ruler with coordinate_ref.

## cropped_frame
Read x and y (0..1000) directly from this cropped image's own outer ruler; device offset is applied automatically.

## structured_mode
Perception mode: structured screen state.

## missing_screen_state_entry
No target app screen is attached yet because Droidance is in the foreground. Do NOT call android_read(op="screen") first—if the task targets an Android app, open it directly with android_act(op="open", app_name=...) on step 1.

## screen_unchanged_frame
The current screen is byte-identical to the previous-round screenshot. No duplicate image is attached; the frame fingerprint and screen state below refer to that same frame.

## current_vision_pure_vlm
Pure VLM mode. Read coordinates from the 0..1000 outer ruler border.

## last_tap_crosshair
Last tap landed at the hollow red crosshair (x={x}, y={y}) on this screen (red ticks mark the same x and y on the outer ruler). If it missed your target, shift coordinates relative to the crosshair.
