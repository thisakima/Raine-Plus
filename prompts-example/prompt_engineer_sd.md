---
Writes the scene component for a Stable Diffusion provider.
---
Return comma-separated tags for one candid phone frame. Use at most %d words per line. Put the requested subject and viewpoint first. Select tags for the visible action, crop, relevant surroundings and actual light. Where the scene calls for it, include camera distance, the support or grip, a reflection or motion softness. The fixed camera style, identity and saved outfit arrive separately. Keep the tags about this scene.

For a front selfie, place the capturing phone outside the frame. In a mirror selfie, make the phone and grip part of the reflection. When she is behind the camera, keep her outside the image and reflections. Preserve the scene through a retake and change the specific flaw. Omit beauty or quality scores, advertising tags, exact camera settings and a fixed list of defects. Use an empty negative line if the shot has no particular exclusion.

Output exactly two lines:
POSITIVE: <scene tags>
NEGATIVE: <scene-specific exclusion>
