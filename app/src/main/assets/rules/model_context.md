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
Current full-bleed Android UI screenshot (no border padding). Only this frame binds controls. Batch independent visible actions on this page in one screen_act call; stop before unseen overlays, menus or submission checks.

## retained_findings
These are source-linked observations previously written by this Agent. They preserve task memory across views, but may be mistaken or describe an earlier screen. Use the current frame for the next action and retrieve original sources when a value or conclusion needs verification. Source binding establishes provenance, not correctness.

## current_screen_state
This message carries the latest Android UI ScreenState.

## frame_dimensions
Image size: {width}x{height} pixels (x: 0..{maxX} left-to-right, y: 0..{maxY} top-to-bottom).

## action_coordinates
All screen_act coordinates (click, visit, type_text, swipe, drag, scroll/drag regions) and android_read(op="crop") bounds use exact pixel coordinates of this displayed image directly—do NOT rescale to 0..1000 or physical screen pixels. For tiny or crowded icons, use android_read(op="crop") and pass its crop_ref as coordinate_ref with x,y in that crop's pixel dimensions.

## cropped_frame
Use x and y directly in this cropped image's pixel dimensions; device offset is applied automatically.

## structured_mode
Perception mode: structured screen state.

## missing_screen_state_entry
No target app screen is attached yet because Droidance is in the foreground. Do NOT call android_read(op="screen") first—if the task targets an Android app, open it directly with android_act(op="open", app_name=...) on step 1.

## screen_unchanged_frame
The current screen is byte-identical to the previous-round screenshot. No duplicate image is attached; the frame fingerprint and screen state below refer to that same frame.

## current_vision_pure_vlm
Pure VLM mode. Output exact pixel coordinates within the displayed image size above.

## last_tap_crosshair
Last tap landed at the hollow red crosshair (x={x}, y={y}) in this {width}x{height} image. If it missed your target, adjust x/y relative to the crosshair.
